package jp.kohaku.roomlink;

import java.util.List;
import jp.kohaku.roomlink.KohakuPolicy.LocalAction;

/** Exercise the Kotlin policy used on the Echo, without a microphone or Muse account. */
public final class KohakuPolicyTest {
    private static final KohakuPolicy policy = KohakuPolicy.INSTANCE;

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static void standbyGreeting() {
        long minute = 60_000L;
        java.time.ZonedDateTime local = java.time.ZonedDateTime.parse("2027-01-01T07:30:00+09:00");
        StandbyGreeting g = new StandbyGreeting(0);
        g.reset(0);
        check(g.onNearby(0, true, local).getText().startsWith("おはよう"));
        check(g.onNearby(minute, true, local.plusMinutes(1)) == null);
        g = new StandbyGreeting(local.toInstant().toEpochMilli());
        g.reset(0);
        check(g.onNearby(20 * minute, true, local.plusMinutes(20)) == null);
        check(g.onNearby(61 * minute, false, local.plusMinutes(61)) == null);
        check(g.onNearby(61 * minute + 250, true, local.plusMinutes(61)) == null);
        check(g.onNearby(75 * minute, true, local.plusMinutes(75)) == null);
        check(g.onNearby(91 * minute, true, local.plusMinutes(91)) != null);
        check(g.onNearby(200 * minute, true, local.withHour(23)) == null);
        check(g.onNearby(300 * minute, true, local.plusDays(1).withHour(6)) == null);
        System.out.println("PASS  standby greeting, presence, cooldown and quiet hours");
    }

    public static void main(String[] args) {
        standbyGreeting();
        check(policy.parseLocalAction("ねえ、こはく、音量を３５％にして")
                .equals(new LocalAction.SetVolume(35)));
        check(policy.parseLocalAction("画面の明るさは？") == LocalAction.Brightness.INSTANCE);
        for (String request : List.of("画面の明るさを百パーセントにして", "自動調光をオンにして", "画面を暗くして")) {
            LocalAction result = policy.parseLocalAction(request);
            check(result instanceof LocalAction.Invalid &&
                    ((LocalAction.Invalid) result).getMessage().contains("Android"));
        }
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
        check(policy.endpointFrames(17, 0) * 20 == 920);
        check(policy.endpointFrames(18, 17) * 20 == 600);
        check(policy.endpointFrames(100, 18) * 20 == 920);
        check(policy.sentences("今日の予定は、午後から会議が一件あります。").equals(
                List.of("今日の予定は、","午後から会議が一件あります。")));
        check(policy.sentences("今日の合計は123,456円です。").size() == 1);
        check(policy.firstPhrase("おはよう") == null);
        check(policy.firstPhrase("料金は123,456円") == null);
        check(policy.firstPhrase("詳しくは https://example.org/item?q=1") == null);
        check(policy.firstPhrase("**今朝の予定は**、次の").equals("今朝の予定は、"));
        check(policy.firstPhrase("おはよう！次の話").equals("おはよう！"));
        check(policy.remainingSpeech("おはよう！", "おはよう！").isEmpty());
        check(policy.remainingSpeech("おはよう！", "おはよう。次です。").equals(List.of("次です。")));
        check(policy.remainingSpeech("今朝の予定は、", "**今朝の予定は**、朝食と読書。").equals(List.of("朝食と読書。")));
        check(policy.remainingSpeech("午前です。", "午後です。").equals(List.of("午後です。")));
        check(policy.remainingSpeech("こんにちは。", "こんにちは。会場は https://example.org/map").equals(List.of("会場は リンク")));
        // A supplementary ideograph straddles the first UTF-16 boundary.
        String text = "あ".repeat(27) + "\uD842\uDFB7" + "い".repeat(51);
        List<String> pieces = policy.sentences(text);
        check(pieces.size() == 3 && String.join("", pieces).equals(text));
        check(pieces.get(0).codePointCount(0, pieces.get(0).length()) == 28);
        check(pieces.get(1).length() == 50 && pieces.get(2).length() == 1);
        System.out.println("PASS  local actions, call intent and TTS chunk boundaries");
    }
}
