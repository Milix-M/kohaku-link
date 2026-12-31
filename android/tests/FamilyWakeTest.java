package jp.kohaku.roomlink;

import jp.nuits.echomuse.customwake.*;
import java.util.List;
import java.nio.file.Files;
import java.nio.file.Path;

/** The host JVM never opens a microphone or loads the Android ONNX JNI library. */
public final class FamilyWakeTest {
    private static final FamilyWake wake = FamilyWake.INSTANCE;

    private static void reject(Runnable operation) {
        try { operation.run(); }
        catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("incomplete enrollment accepted");
    }

    public static void main(String[] args) throws Exception {
        WakeLibrary blank = new WakeLibrary().addModel("テスト");
        WakeLibrary room = blank.appendHouseholdSounds(List.of("room1", "room2", "room3"));
        SpeakerDraft draft = new SpeakerDraft();
        int near = 0, far = 0, talk = 0;
        for (GuidedStep step : GuidedEnrollment.INSTANCE.buildPlan(draft)) {
            if (step instanceof GuidedStep.Countdown) continue;
            SpeakerDraft partial = draft;
            reject(() -> wake.addSpeaker(room, partial));
            if (step instanceof GuidedStep.RecordTalk) draft = draft.appendTalkClip("talk" + ++talk);
            else {
                String clip = step instanceof GuidedStep.RecordNear ? "near" + ++near : "far" + ++far;
                draft = draft.appendUtterance(new EnrolledUtterance(clip, List.of("variant")));
            }
        }
        assert near == 5 && far == 3 && talk == 2;
        SpeakerDraft complete = draft;
        reject(() -> wake.addSpeaker(blank, complete));
        WakeLibrary first = wake.addSpeaker(room, complete);
        assert first.canTrain(first.profile(1));
        WakeLibrary two = wake.addSpeaker(first, complete);
        WakeLibrary corrections = two;
        for (int i = 0; i <= 20; i++) corrections = wake.addFalseTrigger(corrections, "clip" + i);
        assert corrections.profile(1).getSimilarPhrases().size() == 20;
        assert corrections.profile(1).getSimilarPhrases().get(0).equals("clip1");
        assert first.profile(1).getSpeakers().size() == 1 && two.profile(1).getSimilarPhrases().isEmpty();
        assert two.profile(1).withSensitivityLevel(1).getThreshold() > two.profile(1).withSensitivityLevel(5).getThreshold();
        WakeLibrary remaining = wake.removeSpeaker(two, 1);
        assert remaining.profile(1).getSpeakers().get(0).getNumber() == 2;
        assert remaining.getActive() == null && remaining.profile(1).getModel() == null;
        reject(() -> wake.removeSpeaker(remaining, 1));
        WakeLibrary cleared = wake.removeSpeaker(remaining, 2);
        assert cleared.getProfiles().isEmpty() && cleared.getHouseholdSounds().isEmpty();
        Path path = Files.createTempFile("wake-test", ".json");
        try {
            WakeStore store = new WakeStore(path.toFile());
            assert store.getLoadFailed();
            store.resetUnreadable();
            store.update(ignored -> two);
            assert new WakeStore(path.toFile()).getLibrary().equals(two);
            store.update(ignored -> cleared);
            assert new WakeStore(path.toFile()).getLibrary().equals(cleared);
        } finally {
            Files.deleteIfExists(path);
        }
        System.out.println("PASS: family enrollment, incomplete drafts, retraining data, sensitivity, recovery and deletion");
    }
}
