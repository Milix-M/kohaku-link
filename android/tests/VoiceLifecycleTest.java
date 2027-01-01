package jp.kohaku.roomlink;

import java.util.*;
import java.util.concurrent.*;
import kotlin.Unit;
import jp.nuits.muse.protocol.ChatReceipt;
import jp.nuits.muse.protocol.ChatResult;
import jp.nuits.muse.protocol.ChatSendState;
import jp.nuits.muse.protocol.VoiceCallEvent.*;

public final class VoiceLifecycleTest {
    private static void check(boolean value) {
        if (!value) throw new AssertionError();
    }

    private static ChatResult result(String id, boolean side, ChatSendState state) {
        ChatReceipt receipt = new ChatReceipt("message", id, null, side);
        return new ChatResult(state, receipt, Collections.emptyList(), null, null);
    }

    public static void main(String[] args) throws Exception {
        bufferedInput();
        localCaptions();
        streamingReply();
        sequentialSpeech();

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

    private static void sequentialSpeech() {
        List<String> spoken = new ArrayList<>();
        CallPlayback queue = new CallPlayback((event, text) -> {
            check(event.equals("say"));
            spoken.add(text);
            return Unit.INSTANCE;
        });
        queue.event(new TranscriptDone("1", "A"));
        queue.event(new TranscriptDone("2", "B"));
        check(queue.getBusy() && spoken.equals(Arrays.asList("A")));
        queue.complete(false);
        check(queue.getBusy() && spoken.equals(Arrays.asList("A", "B")));
        queue.complete(false);
        check(!queue.getBusy());
        queue.event(new TranscriptDone("3", "C"));
        queue.event(new TranscriptDone("4", "discard"));
        queue.clear();
        queue.complete(false);
        check(!queue.getBusy());
        queue.event(new TranscriptDone("5", "D"));
        check(spoken.equals(Arrays.asList("A", "B", "C", "D")));
        queue.complete(false);
        check(!queue.getBusy());
    }

    private static void streamingReply() throws Exception {
        // Replay a fixed packet timeline. This measures dispatch to TTS, not network or native TTS speed.
        List<String> events = new ArrayList<>();
        List<Integer> dispatch = new ArrayList<>();
        int[] clock = {0};
        CallPlayback q = new CallPlayback((event, text) -> {
            if (!event.equals("caption")) {
                events.add(event + "/" + text);
                dispatch.add(clock[0]);
            }
            return Unit.INSTANCE;
        });
        q.event(new ResponseStarted("r"));
        String[] packets = {"おは", "よう", "。", "今日は", "朝から", "音楽を", "聴こ", "う", "。"};
        for (String packet : packets) {
            q.event(new TranscriptDelta("r", packet));
            clock[0] += 100;
        }
        check(events.equals(List.of("sayFirst/おはよう。")) && q.getBusy());
        String finalText = "おはよう。今日は朝から散歩しよう。";
        check(finalText.equals(q.event(new TranscriptDone("r", finalText))));
        check(q.event(new ResponseDone("r", "completed")) == null);
        check(q.event(new TranscriptDone("r", finalText)) == null);
        check(events.equals(List.of("sayFirst/おはよう。", "sayDone/" + finalText)));
        check(dispatch.equals(List.of(200, 900)));
        System.out.println("PASS: simulated TTS dispatch at " + dispatch.get(0)
            + " ms, full transcript at " + dispatch.get(1) + " ms");
        q.complete(false);
        check(!q.getBusy());

        // Prefetch and stop can each arrive while a synthesis worker waits for the suffix.
        ExecutorService io = Executors.newFixedThreadPool(2);
        try {
            CallSpeech first = new CallSpeech("おはよう。");
            Future<List<String>> suffix = io.submit(first::remaining);
            first.finish(finalText);
            first.finish("ignored");
            check(suffix.get(2, TimeUnit.SECONDS).equals(List.of("今日は朝から散歩しよう。")));
            check(first.getTranscript().equals(finalText));
            CallSpeech stopped = new CallSpeech("おはよう。");
            Future<List<String>> waiting = io.submit(stopped::remaining);
            stopped.cancel();
            stopped.finish(finalText);
            check(waiting.get(2, TimeUnit.SECONDS).isEmpty());
        } finally {
            io.shutdownNow();
        }

        events.clear();
        q.event(new TranscriptDelta("cut", "先に読んで。"));
        q.event(new TranscriptDone("next", "次です"));
        q.event(new ResponseDone("cut", "cancelled"));
        q.event(new TranscriptDone("cut", "遅れて到着"));
        q.complete(false); // stale completion racing cancellation
        check(events.equals(List.of("sayFirst/先に読んで。", "sayCancel/")));
        q.complete(true);
        check(events.get(2).equals("say/次です"));
        q.complete(false);
        check(!q.getBusy());

        events.clear();
        q.event(new TranscriptDone("reading", "再生中"));
        q.event(new TranscriptDone("waiting", "待機中"));
        q.event(new PlaybackFlushed(List.of("waiting", "reading")));
        q.event(new ResponseDone("reading", "cancelled"));
        q.complete(true);
        check(!q.getBusy() && events.equals(List.of("say/再生中", "sayCancel/")));

        events.clear();
        q.event(new TranscriptDelta("interrupted", "途中です。"));
        q.clear();
        q.event(new TranscriptDelta("interrupted", "続き"));
        q.event(new TranscriptDone("interrupted", "続き"));
        q.event(new TranscriptDelta("short", "短い"));
        q.event(new ResponseDone("short", "failed"));
        q.event(new TranscriptDone("short", "古い返答"));
        check(!q.getBusy() && events.equals(List.of("sayFirst/途中です。")));
        events.clear();
        for (int i = 0; i < 2; i++) {
            q.event(new ResponseStarted(null));
            q.event(new TranscriptDelta(null, "短い"));
            check("短い".equals(q.event(new ResponseDone(null, "completed"))));
            q.complete(false);
        }
        check(events.equals(List.of("say/短い", "say/短い")));
        System.out.println("PASS: streamed phrase, corrected suffix, cancellation and duplicate terminal events");
    }

    private static void bufferedInput() {
        List<Integer> received = new ArrayList<>();
        CallInput input = new CallInput(pcm -> {
            received.add((int) pcm[0]);
            return Unit.INSTANCE;
        });
        check(input.getRealtime() && input.getWakePreRollBytes() == null);
        check(input.backlogBytes() == 0 && input.poll() == null);
        byte[] first = new byte[1920];
        first[0] = 42;
        input.offer(first, 100L, 2.5);
        input.offer(new byte[] { 17, 0 }, 140L, 1.3);
        check(received.isEmpty()); // Neither transmission nor ASR before call admission.
        check(input.armReadyCue(200L));
        input.offer(new byte[] { 55, 0 }, 460L, 1);
        input.offer(new byte[] { 34, 0 }, 500L, 1);
        check(input.backlogBytes() == 1924 && input.getInputLatencyMs() == 40L);
        check(input.poll() == first && input.getAutoGainScale() == 2.5);
        check(input.poll()[0] == 17 && input.getAutoGainScale() == 1.3);
        check(input.poll()[0] == 34 && input.poll() == null);
        check(received.equals(Arrays.asList(42, 17, 34)));
        input.offer(new byte[] { 0, 12 }, 501L, 1);
        check(!input.armReadyCue(600L)); // A chime would cut the user's question in half.
        input.interrupt(800L);
        input.offer(first, 780L, 1);
        check(input.poll() == null);
        for (int i = 0; i < 1750; i++) input.offer(first, 800 + 40L * i, 1);
        check(input.backlogBytes() == 70 * 48000 && input.getInputLatencyMs() == 2000L);
        input.close();
        input.offer(first, 71000L, 1);
        input.close();
        check(input.backlogBytes() == 0 && input.poll() == null && received.size() == 3);
        System.out.println("PASS: post-wake FIFO, per-frame gain, chime suppression, 70 s backlog and cancellation");
    }

    private static void localCaptions() {
        List<short[]> clips = new ArrayList<>();
        CallCaptions stream = new CallCaptions(pcm -> { clips.add(pcm); return Unit.INSTANCE; });
        byte[] silence = new byte[960]; // 20 ms of 24 kHz PCM16LE.
        byte[] signal = new byte[960];
        for (int i = 0; i < signal.length; i += 2) signal[i + 1] = (byte) (i % 96 < 48 ? 7 : -7);
        for (int i = 0; i < 40; i++) stream.accept(silence);
        stream.accept(signal);
        for (int i = 0; i < 40; i++) stream.accept(silence);
        check(clips.isEmpty()); // Neither silence nor one isolated spike triggers recognition.
        stream.reset();
        for (int i = 0; i < 10; i++) {
            stream.accept(Arrays.copyOfRange(signal, 0, 242));
            stream.accept(Arrays.copyOfRange(signal, 242, signal.length));
        }
        for (int i = 0; i < 18; i++) stream.accept(silence);
        check(clips.size() == 1 && clips.get(0).length == 6400);
        check(clips.get(0)[1600] == 1792 && clips.get(0)[1616] == -1792);
        for (int i = 0; i < 7; i++) stream.accept(signal);
        stream.reset(); // Interrupted speaker must not bleed into the next segment.
        stream.finish();
        check(clips.size() == 1);
        for (int i = 0; i < 560; i++) stream.accept(signal);
        stream.finish();
        check(clips.size() == 4);
        for (short[] clip : clips) check(clip.length <= 8 * 16000);
        System.out.println("PASS: segmented local captions, partial packets, downsampling, silence and interruption");
    }

    private static void expectWaiting(Future<MicLease> task) throws Exception {
        try {
            task.get(100, TimeUnit.MILLISECONDS);
            throw new AssertionError("A second recorder acquired the microphone");
        } catch (TimeoutException expected) {}
    }
}
