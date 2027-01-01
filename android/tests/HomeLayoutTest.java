package jp.kohaku.roomlink;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Phone settings, local approval text, and display.card routing on the host JVM. */
public final class HomeLayoutTest {
    private static JSONObject item(int slot, String kind) {
        return new JSONObject().put("slot", slot).put("kind", kind);
    }

    private static JSONObject home(JSONObject... widgets) {
        return new JSONObject().put("clock", "large").put("date", true)
            .put("widgets", new JSONArray(widgets));
    }

    private static HomeLayout parse(JSONObject input) {
        return HomeLayout.Companion.parse(input);
    }

    private static void reject(Runnable operation) {
        try { operation.run(); }
        catch (IllegalArgumentException | JSONException expected) { return; }
        throw new AssertionError("Unexpectedly accepted invalid layout or target");
    }

    private static void roundTrip() {
        HomeLayout empty = parse(home());
        assert empty.equals(new HomeLayout());
        assert empty.summary().contains("ウィジェットなし");
        assert empty.target("", "今日の予定") == null;

        String prompt = "あ".repeat(119) + "終";
        HomeLayout layout = parse(home(
            item(2, "muse").put("wide", true).put("label", "  運行情報  ").put("prompt", prompt),
            item(1, "music"), item(0, "status")
        ).put("clock", "compact").put("date", false));
        assert layout.equals(parse(new JSONObject(layout.toJson().toString())));
        assert layout.getWidgets().get(0).getTitle().equals("端末");
        assert layout.getWidgets().get(1).getTitle().equals("再生中");
        assert !layout.getWidgets().get(1).getAcceptsMuse();
        assert layout.target("3", "").getTitle().equals("運行情報");
        assert layout.summary().contains("時計 小　日付 非表示");
        assert layout.summary().contains("下段全幅") && layout.summary().contains("運行情報");
        assert layout.summary().contains(prompt);
        assert parse(home().put("clock", "hidden")).summary().contains("時計 非表示");
        reject(() -> layout.target("4", "運行情報")); // right half is not a separate target
        reject(() -> layout.target("2", "運行情報"));
        reject(() -> layout.target("music", "運行情報"));
    }

    private static void previews() {
        var text = HomeText.INSTANCE;
        var agenda = text.agenda("・9：05　図書館\n\n13:00  駅前で集合\r\n");
        assert agenda.size() == 2;
        assert agenda.get(0).getTime().equals("9:05");
        assert agenda.get(1).getTitle().equals("駅前で集合");
        assert text.agenda("終日  お休み\n09:00  散歩") == null;
        assert text.agenda("25:00 不明") == null;
        assert text.agenda("予定はありません") == null;
        assert text.items("- ミルク\n・パン\n\nA・B").equals(java.util.List.of("ミルク", "パン", "A・B"));
    }

    private static void columns() {
        HomeLayout layout = parse(home(item(0, "schedule").put("tall", true).put("refreshMinutes", 15),
            item(1, "list"), item(3, "memo")));
        assert layout.summary().contains("左列・縦長　予定");
        assert layout.equals(parse(layout.toJson()));
        assert !layout.toJson().getJSONArray("widgets").getJSONObject(1).has("tall");
        assert parse(home(item(0,"muse").put("tall",true),item(1,"muse").put("tall",true)))
            .summary().contains("右列・縦長");
        reject(() -> parse(home(item(2, "memo").put("tall", true))));
        reject(() -> parse(home(item(0, "memo").put("tall", "true"))));
        reject(() -> parse(home(item(0, "memo").put("tall", true).put("wide", true))));
        reject(() -> parse(home(item(2, "list"), item(0, "memo").put("tall", true))));
        reject(() -> parse(home(item(1, "list").put("tall", true), item(2, "memo").put("wide", true))));
        HomeCards cards = new HomeCards(layout,null,1000);
        cards.put(layout.target("schedule",""),"予定","14:30 会議",0,1000);
        cards.rearrange(parse(home(item(1,"schedule").put("tall",true).put("refreshMinutes",15))));
        assert cards.get(1).getText().equals("14:30 会議") && cards.due(2000)==null;
        assert cards.slots().length()==1;
    }

    private static void refreshSettings() {
        HomeLayout manual = parse(home(item(0, "schedule")));
        assert manual.getWidgets().get(0).getRefreshMinutes() == 0;
        assert manual.equals(parse(home(item(0, "schedule").put("refreshMinutes", 0))));
        assert !manual.toJson().getJSONArray("widgets").getJSONObject(0).has("refreshMinutes");
        assert !manual.summary().contains("自動更新");

        for (int minutes : new int[]{15, 30, 60, 180, 360}) {
            HomeLayout auto = parse(home(item(0, "schedule").put("refreshMinutes", minutes)));
            assert auto.equals(parse(new JSONObject(auto.toJson().toString())));
            assert auto.getWidgets().get(0).getRefreshMinutes() == minutes;
            String interval = minutes < 60 ? minutes + "分ごと" : minutes / 60 + "時間ごと";
            assert auto.summary().contains("自動更新 " + interval);
            assert auto.summary().contains("今日の予定を時刻順に教えて");
        }
        HomeLayout mixed = parse(home(
            item(0, "list").put("refreshMinutes", 30),
            item(1, "memo").put("refreshMinutes", 60).put("prompt", "仕事のメモを教えて"),
            item(2, "muse").put("refreshMinutes", 180).put("prompt", "帰りの電車は？"),
            item(3, "muse")));
        for (HomeWidget widget : mixed.getWidgets()) {
            if (widget.getRefreshMinutes() > 0) assert mixed.summary().contains(HomeCardsKt.getQuestion(widget));
        }
        assert !mixed.summary().contains("最近のメモを教えて");
        assert mixed.equals(parse(mixed.toJson()));

        for (Object invalid : new Object[]{-15, 1, 15.5, 90, 720, 4294967311L, "15", true, JSONObject.NULL})
            reject(() -> parse(home(item(0, "list").put("refreshMinutes", invalid))));
        for (String kind : new String[]{"music", "status", "muse"})
            reject(() -> parse(home(item(0, kind).put("refreshMinutes", 15))));
        reject(() -> parse(home(item(0, "muse").put("refreshMinutes", 15).put("prompt", "　 "))));

        HomeCards cards = new HomeCards(manual, null, 0);
        cards.put(manual.target("1", ""), "予定", "昼食", 0, 1000);
        for (int minutes : new int[]{15, 60, 0}) {
            HomeLayout next = parse(home(item(0, "schedule").put("refreshMinutes", minutes)));
            cards.rearrange(next);
            cards = new HomeCards(next, cards.encode(), 2000);
            assert cards.get(0).equals(new HomeCard("予定", "昼食", 1000, 0));
        }
    }

    private static void scheduledReads() {
        long now = 1_000_000_000L;
        long quarter = 15 * 60_000L;
        HomeLayout layout = parse(home(item(0, "schedule").put("refreshMinutes", 15),
            item(1, "memo"), item(2, "muse").put("prompt", "明日の持ち物").put("refreshMinutes", 60)));
        HomeCards cards = new HomeCards(layout, null, now);
        HomeWidget first = cards.due(now);
        assert first.getSlot() == 0;
        cards.markChecked(first, now); // even an interrupted fetch consumes this interval
        cards = new HomeCards(layout, cards.encode(), now + 1);
        HomeWidget second = cards.due(now + 1);
        assert second.getSlot() == 2;
        cards.put(second, "明日", "水筒", 0, now + 2);
        assert cards.due(now + quarter - 1) == null;
        assert cards.due(now + quarter).equals(first);
        cards.put(first, "予定", "昼食", 0, now + quarter);
        cards.markChecked(first, now + 2 * quarter); // failed periodic request, retain old text
        assert cards.due(now + 2 * quarter + 1) == null;
        assert cards.get(0).getText().equals("昼食");
        cards.clear(0);
        cards.markChecked(first, now + 2 * quarter + 100);
        HomeLayout moved = parse(home(item(1, "schedule").put("refreshMinutes", 30), item(2, "memo")));
        cards.rearrange(moved);
        cards = new HomeCards(moved, cards.encode(), now + 3 * quarter);
        assert cards.due(now + 4 * quarter) == null;
        assert cards.due(now + 4 * quarter + 100).getSlot() == 1;
        assert cards.due(now - 10_000) != null; // wall clock correction cannot freeze a widget
        cards.rearrange(parse(home(item(1, "schedule"))));
        assert cards.due(Long.MAX_VALUE) == null;
        assert cards.encode() == null;
    }

    private static void routing() {
        HomeLayout cards = parse(home(item(0, "list"), item(1, "memo"),
            item(2, "schedule"), item(3, "muse").put("label", "旅行の予定")));
        assert cards.target("", "今日の予定").getSlot() == 2;
        assert cards.target("", "買い物リスト").getSlot() == 0;
        assert cards.target("", "備忘録").getSlot() == 1;
        assert cards.target("", "旅行の予定").getSlot() == 3;
        assert cards.target("", "その他").getSlot() == 3;
        assert cards.target("list", "今日の予定").getSlot() == 0;
        assert cards.target("3", "旅行の予定").getSlot() == 2;

        HomeLayout multi = parse(home(item(3, "muse").put("label", "電車"), item(0, "muse")));
        assert multi.target("muse", "電車").getSlot() == 0;
        assert multi.target("4", "その他").getSlot() == 3;
        assert multi.target("", "電車").getSlot() == 3;
        assert multi.target("", "買い物").getSlot() == 0;
        for (String target : new String[]{"0", "2", "5", "01", " ", "memo", "unknown"})
            reject(() -> multi.target(target, "電車"));
        assert parse(home(item(0, "list"))).target("", "カレンダー") == null;
    }

    private static void invalidLayouts() {
        for (String key : new String[]{"clock", "date", "widgets"}) {
            JSONObject incomplete = home();
            incomplete.remove(key);
            reject(() -> parse(incomplete));
        }
        reject(() -> parse(home().put("date", "true")));
        reject(() -> parse(home().put("clock", "mini")));
        reject(() -> parse(home().put("unknown", true)));
        reject(() -> parse(home().put("widgets", new JSONArray().put(JSONObject.NULL))));
        reject(() -> parse(home(item(0, "memo").put("unknown", true))));
        reject(() -> parse(home(item(0, "memo").put("wide", "false"))));
        reject(() -> parse(home(item(0, "memo").put("prompt", JSONObject.NULL))));
        reject(() -> parse(home(item(0, "memo").put("label", 1))));
        reject(() -> parse(home(item(0, "other"))));
        reject(() -> parse(home(item(0, "music").put("prompt", "予定"))));
        reject(() -> parse(home(item(0, "status").put("label", "予定"))));
        for (Object slot : new Object[]{-1, 4, 0.5, "1", false, 4294967296L})
            reject(() -> parse(home(item(0, "list").put("slot", slot))));
        reject(() -> parse(home(item(1, "memo").put("wide", true))));
        reject(() -> parse(home(item(0, "memo"), item(0, "muse"))));
        reject(() -> parse(home(item(0, "memo"), item(1, "memo"))));
        reject(() -> parse(home(item(3, "memo"), item(2, "list").put("wide", true))));
        reject(() -> parse(home(item(0, "list").put("wide", true), item(1, "status"))));
        reject(() -> parse(home(item(0, "memo").put("label", "字".repeat(21)))));
        reject(() -> parse(home(item(0, "memo").put("prompt", "字".repeat(121)))));
        for (char bad : new char[]{'\0', '\r', '\n', '\u0085', '\u2028', '\u202e', '\u2066', '\ud800', '\udc00'})
            reject(() -> parse(home(item(0, "muse").put("prompt", "質問" + bad))));
        String pair = Character.toString(0x20bb7);
        assert parse(home(item(0, "memo").put("label", pair.repeat(10))))
            .target("memo", "").getTitle().length() == 20;
    }

    private static void persistenceAndPrivacy() {
        HomeLayout layout = parse(home(item(0, "status"), item(1, "memo"),
            item(2, "music"), item(3, "muse").put("label", "路線").put("prompt", "運行情報")));
        HomeCards cards = new HomeCards(layout, null, 1000);
        HomeWidget memo = layout.target("memo", "");
        HomeWidget custom = layout.target("4", "");
        assert HomeCardsKt.getQuestion(custom).equals("運行情報");
        assert !HomeCardsKt.getQuestion(memo).isBlank();
        cards.put(memo, "過去", "置き換える値", 0, 1000);
        cards.put(memo, "  見出し  ", "  本文  ", 0, 2000);
        cards.put(custom, "運休", "区間A", 5, 2000);
        reject(() -> cards.put(layout.getWidgets().get(0), "", "本文", 0, 2000));
        reject(() -> cards.put(custom, "", "空欄", 86401, 2000));
        reject(() -> cards.put(custom, "", "  ", 0, 2000));
        reject(() -> cards.put(custom, "", "字".repeat(401), 0, 2000));

        // Muse can discover destinations, not labels, prompts, titles or card bodies.
        assert cards.slots().similar(new JSONArray()
            .put(new JSONObject().put("widget", "2").put("kind", "memo"))
            .put(new JSONObject().put("widget", "4").put("kind", "muse")));
        String phone = cards.getLayout().toJson().toString();
        assert phone.contains("運行情報") && !phone.contains("区間A");
        assert !phone.contains("見出し") && !phone.contains("本文") && !phone.contains("運休");
        String saved = cards.encode();
        assert saved != null && !saved.contains("置き換える値");
        assert new HomeCards(layout, "invalid", 2000).encode() == null;
        assert new HomeCards(parse(home(item(1, "memo"))), saved, 2000).encode() == null;
        HomeCards restored = new HomeCards(layout, saved, 6999);
        assert restored.get(1).equals(new HomeCard("見出し", "本文", 2000, 0));
        assert restored.get(3).equals(new HomeCard("運休", "区間A", 2000, 7000));
        assert new HomeCards(layout, saved, 7000).get(3) == null;
        assert !restored.expire(6999) && restored.expire(7000);
        assert restored.get(3) == null && restored.get(1) != null;
        assert !restored.expire(Long.MAX_VALUE);
        restored.clear(1);
        assert restored.encode() == null;
        cards.clear(1);
        assert cards.get(1) == null && cards.get(3) != null;
        cards.clearAll();
        assert cards.encode() == null;
    }

    private static void rearrange() {
        JSONObject route = item(1, "muse").put("prompt", "経路");
        HomeLayout initial = parse(home(item(0, "memo"), route));
        HomeCards cards = new HomeCards(initial, null, 0);
        HomeWidget original = initial.target("2", "");
        cards.put(original, "", "旧経路", 10, 1000);
        cards.put(initial.target("memo", ""), "", "伝言", 0, 1000);
        cards.rearrange(parse(home(route.put("slot", 0).put("wide", true), item(3, "memo"))));
        assert cards.get(0).getText().equals("旧経路") && cards.get(0).getExpires() == 11000;
        assert cards.get(1) == null && cards.get(3).getText().equals("伝言");
        reject(() -> cards.put(original, "", "古い応答", 0, 2000));
        cards.rearrange(parse(home(route.put("prompt", "別の路線"))));
        assert cards.encode() == null; // changed prompt and deleted memo

        cards.rearrange(parse(home(item(2, "muse"))));
        cards.put(cards.getLayout().target("3", ""), "", "同じ種類", 0, 3000);
        cards.rearrange(parse(home(item(0, "muse"), item(2, "muse"))));
        assert cards.get(0) == null && cards.get(2).getText().equals("同じ種類");
        cards.rearrange(parse(home(item(0, "muse"), item(1, "muse"), item(3, "muse"))));
        assert cards.get(0) == null && cards.get(1).getText().equals("同じ種類");
        assert cards.get(2) == null && cards.get(3) == null;
        cards.rearrange(parse(home(item(1, "status"))));
        assert cards.encode() == null;
    }

    public static void main(String[] args) {
        roundTrip();
        columns();
        previews();
        refreshSettings();
        scheduledReads();
        routing();
        invalidLayouts();
        persistenceAndPrivacy();
        rearrange();
        System.out.println("PASS  home layouts, refresh settings, approval, routing, privacy, expiry and rearrangement");
    }
}
