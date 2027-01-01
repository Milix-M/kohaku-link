package jp.kohaku.roomlink

import org.json.JSONArray
import org.json.JSONObject

private val widgetTitles = mapOf(
    "muse" to "Muse", "schedule" to "予定", "list" to "リスト", "memo" to "メモ",
    "music" to "再生中", "status" to "端末"
)
private val refreshIntervals = setOf(15, 30, 60, 180, 360)

/** The slot is the top-left cell of a widget, numbered from zero in reading order. */
internal data class HomeWidget(
    val slot: Int, val kind: String, val wide: Boolean = false,
    val label: String = "", val prompt: String = "", val refreshMinutes: Int = 0,
    val tall: Boolean = false
) {
    val acceptsMuse get() = kind != "music" && kind != "status"
    val title get() = label.ifEmpty { widgetTitles.getValue(kind) }
    fun intervalLabel() = if (refreshMinutes < 60) "${refreshMinutes}分ごと" else "${refreshMinutes / 60}時間ごと"

    init {
        require(slot in 0..3 && (!wide || slot % 2 == 0) && kind in widgetTitles)
        require(!tall || (!wide && slot < 2))
        require(acceptsMuse || (label.isEmpty() && prompt.isEmpty()))
        require(refreshMinutes == 0 || (refreshMinutes in refreshIntervals && question.isNotBlank()))
    }

    fun toJson(): JSONObject = JSONObject().put("slot", slot).put("kind", kind)
        .put("wide", wide).put("label", label).put("prompt", prompt)
        .apply {
            if (tall) put("tall", true)
            if (refreshMinutes > 0) put("refreshMinutes", refreshMinutes)
        }
}

/** Only the layout and user-defined prompts travel to the phone, never displayed content. */
internal data class HomeLayout(
    val clock: String = "large", val date: Boolean = true,
    val widgets: List<HomeWidget> = emptyList()
) {
    init {
        require(clock in setOf("large", "compact", "hidden"))
        val occupied = mutableSetOf<Int>()
        val kinds = mutableSetOf<String>()
        for (w in widgets) {
            require(occupied.add(w.slot) && (!w.wide || occupied.add(w.slot + 1)))
            require(!w.tall || occupied.add(w.slot + 2))
            require(w.kind == "muse" || kinds.add(w.kind))
        }
    }

    fun toJson(): JSONObject = JSONObject().put("clock", clock).put("date", date)
        .put("widgets", JSONArray(widgets.map { it.toJson() }))

    /** Display the complete question before granting the phone's requested change. */
    fun summary(): String = buildString {
        val size = when (clock) { "large" -> "大"; "compact" -> "小"; else -> "非表示" }
        append("ホーム　時計 $size　日付 ${if (date) "表示" else "非表示"}")
        if (widgets.isEmpty()) append("\nウィジェットなし")
        for (w in widgets) {
            val row = if (w.slot < 2) "上段" else "下段"
            val width = if (w.wide) "全幅" else if (w.slot % 2 == 0) "左" else "右"
            val position = if (w.tall) "${width}列・縦長" else "$row$width"
            append("\n$position　${widgetTitles.getValue(w.kind)}")
            if (w.label.isNotEmpty()) append("「${w.label}」")
            if (w.refreshMinutes > 0) append("　自動更新 ${w.intervalLabel()}")
            if (w.refreshMinutes > 0 || w.prompt.isNotEmpty()) append("\n　Museへの質問　${w.question}")
        }
    }

    /**
     * display.card targets use one-based slot numbers or a Muse widget kind.
     * Only legacy calls without a target may fall back to the original overlay (null).
     */
    fun target(target: String, title: String): HomeWidget? {
        if (target.isNotEmpty()) {
            return requireNotNull(widgets.firstOrNull {
                it.acceptsMuse && (target == (it.slot + 1).toString() || target == it.kind)
            })
        }
        val name = title.trim()
        widgets.firstOrNull { it.label.isNotEmpty() && it.label == name }?.let { return it }
        val inferred = when {
            schedule.containsMatchIn(name) -> "schedule"
            list.containsMatchIn(name) -> "list"
            memo.containsMatchIn(name) -> "memo"
            else -> "muse"
        }
        return widgets.firstOrNull { it.kind == inferred } ?: widgets.firstOrNull { it.kind == "muse" }
    }

    companion object {
        private val schedule = Regex("予定|カレンダー|スケジュール|日程|会議")
        private val list = Regex("リスト|買い?物|買うもの|やること|タスク|to-?do", RegexOption.IGNORE_CASE)
        private val memo = Regex("メモ|伝言|覚え書|備忘録|ノート")
        private val forbidden = Regex("[\\u0000-\\u001f\\u007f-\\u009f\\u061c\\u200e\\u200f\\u2028-\\u202e\\u2066-\\u206f]")
        private val layoutKeys = setOf("clock", "date", "widgets")
        private val widgetKeys = setOf("slot", "kind", "wide", "tall", "label", "prompt", "refreshMinutes")

        private fun integer(o: JSONObject, key: String): Int {
            val value = o.get(key)
            require(value is Number && value.toInt().toDouble() == value.toDouble())
            return value.toInt()
        }

        private fun text(o: JSONObject, key: String, limit: Int): String {
            if (!o.has(key)) return ""
            val value = o.get(key)
            require(value is String && value.length <= limit && !forbidden.containsMatchIn(value))
            require(value.codePoints().noneMatch { it in 0xd800..0xdfff })
            return value.trim()
        }

        /** Validate all types explicitly. Android's getString/getBoolean/getInt coerce inputs. */
        fun parse(json: JSONObject): HomeLayout {
            require(json.keys().asSequence().all { it in layoutKeys })
            val clock = json.get("clock")
            val date = json.get("date")
            require(clock is String && date is Boolean)
            val items = json.getJSONArray("widgets")
            require(items.length() <= 4)
            val widgets = List(items.length()) { index ->
                val obj = items.getJSONObject(index)
                require(obj.keys().asSequence().all { it in widgetKeys })
                val slot = integer(obj, "slot")
                val kind = obj.get("kind")
                val wide = if (obj.has("wide")) obj.get("wide") else false
                val tall = if (obj.has("tall")) obj.get("tall") else false
                val refresh = if (obj.has("refreshMinutes")) integer(obj, "refreshMinutes") else 0
                require(kind is String && wide is Boolean && tall is Boolean)
                HomeWidget(slot, kind, wide, text(obj, "label", 20), text(obj, "prompt", 120), refresh, tall)
            }
            return HomeLayout(clock, date, widgets.sortedBy { it.slot })
        }
    }
}
