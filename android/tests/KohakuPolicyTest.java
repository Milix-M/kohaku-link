package jp.kohaku.roomlink;

import java.util.List;
import jp.kohaku.roomlink.KohakuPolicy.LocalAction;

/** Exercise the Kotlin policy used on the Echo, without a microphone or Muse account. */
public final class KohakuPolicyTest {
    private static final KohakuPolicy policy = KohakuPolicy.INSTANCE;

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    public static void main(String[] args) {
        check(policy.parseLocalAction("ねえ、こはく、音量を３５％にして")
                .equals(new LocalAction.SetVolume(35)));
        check(policy.parseLocalAction("画面の明るさを百パーセントにして")
                .equals(new LocalAction.SetBrightness(100)));
        check(policy.parseLocalAction("音量を零にして").equals(new LocalAction.SetVolume(0)));
        for (String input : List.of("音量を101%にして", "画面を-1にして", "音量を1.5にして", "40%にして")) {
            check(policy.parseLocalAction(input) instanceof LocalAction.Invalid);
        }
        for (String input : List.of("音量を", "音量を30にして明るさを50にして", "「画面を暗くして」と言った")) {
            check(policy.parseLocalAction(input) == null);
        }
        check(policy.isMuseCallRequest("ミューズと通話して！"));
        check(!policy.isMuseCallRequest("ミューズと通話してもいい？"));
        check(policy.isEndRequest("待機に戻って。"));
        check(!policy.isEndRequest("まだ待機に戻ってほしくない"));

        check(policy.sentences("  **_#  ").isEmpty());
        check(policy.sentences("**案内** https://example.org/path").equals(List.of("案内 リンク")));
        // A supplementary ideograph straddles the first UTF-16 boundary.
        String text = "あ".repeat(27) + "\uD842\uDFB7" + "い".repeat(51);
        List<String> pieces = policy.sentences(text);
        check(pieces.size() == 3 && String.join("", pieces).equals(text));
        check(pieces.get(0).codePointCount(0, pieces.get(0).length()) == 28);
        check(pieces.get(1).length() == 50 && pieces.get(2).length() == 1);
        System.out.println("PASS  local actions, call intent and TTS chunk boundaries");
    }
}
