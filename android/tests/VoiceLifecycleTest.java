package jp.kohaku.roomlink;

import java.util.*;
import java.util.concurrent.*;
import kotlin.Unit;
import jp.nuits.muse.protocol.ChatReceipt;
import jp.nuits.muse.protocol.ChatResult;
import jp.nuits.muse.protocol.ChatSendState;

public final class VoiceLifecycleTest {
    private static void check(boolean value) {
        if (!value) throw new AssertionError();
    }

    private static ChatResult result(String id, boolean side, ChatSendState state) {
        ChatReceipt receipt = new ChatReceipt("message", id, null, side);
        return new ChatResult(state, receipt, Collections.emptyList(), null, null);
    }

    public static void main(String[] args) throws Exception {
        List<String> spoken = new ArrayList<>();
        CallPlayback queue = new CallPlayback(text -> { spoken.add(text); return Unit.INSTANCE; });
        queue.enqueue("A");
        queue.enqueue("B");
        check(queue.getBusy() && spoken.equals(Arrays.asList("A")));
        queue.complete();
        check(queue.getBusy() && spoken.equals(Arrays.asList("A", "B")));
        queue.complete();
        check(!queue.getBusy());
        queue.enqueue("C");
        queue.enqueue("discard");
        queue.clear();
        queue.complete();
        check(!queue.getBusy());
        queue.enqueue("D");
        check(spoken.equals(Arrays.asList("A", "B", "C", "D")));
        queue.complete();
        check(!queue.getBusy());

        // Simulate RTC releasing on a different worker while the foreground and service wait.
        ExecutorService io = Executors.newFixedThreadPool(2);
        try {
            MicLease rtc = Objects.requireNonNull(MicLease.acquire());
            Future<MicLease> wake = io.submit(MicLease::acquire);
            expectWaiting(wake);
            io.submit(rtc::close).get();
            MicLease foreground = Objects.requireNonNull(wake.get(2, TimeUnit.SECONDS));
            rtc.close();
            Future<MicLease> background = io.submit(MicLease::acquire);
            expectWaiting(background);
            foreground.close();
            Objects.requireNonNull(background.get(2, TimeUnit.SECONDS)).close();
        } finally {
            io.shutdownNow();
        }
        ChatResult side = result("new", true, ChatSendState.ACKNOWLEDGED);
        check(MuseLinkKt.confirmsSideChat("new", side));
        check(!MuseLinkKt.confirmsSideChat("old", side));
        check(!MuseLinkKt.confirmsSideChat(null, side));
        check(!MuseLinkKt.confirmsSideChat("new", result("new", false, ChatSendState.ACKNOWLEDGED)));
        check(!MuseLinkKt.confirmsSideChat("new", result("new", true, ChatSendState.REJECTED)));
        check(!MuseLinkKt.confirmsSideChat("new", result("new", true, ChatSendState.UNKNOWN)));
        System.out.println("PASS: thread acknowledgement, rejection and mismatch");
        System.out.println("PASS: sequential speech, interrupt, exclusive mic handoff, duplicate release");
    }

    private static void expectWaiting(Future<MicLease> task) throws Exception {
        try {
            task.get(100, TimeUnit.MILLISECONDS);
            throw new AssertionError("A second recorder acquired the microphone");
        } catch (TimeoutException expected) {}
    }
}
