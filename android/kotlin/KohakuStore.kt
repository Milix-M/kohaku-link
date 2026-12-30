package jp.kohaku.roomlink

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.*

/** Native local persistence for timers, reminders, and shopping (for Muse skills). */
internal class KohakuStore(context: Context) {
    data class AlertItem(val kind: String, val label: String, var at: Long)

    private val prefs = context.getSharedPreferences("kohaku_native_store", Context.MODE_PRIVATE)
    val alerts = ArrayList<AlertItem>()
    val shopping = ArrayList<String>()

    init {
        load()
    }

    @Synchronized
    private fun load() {
        alerts.clear()
        shopping.clear()
        runCatching {
            val a = JSONArray(prefs.getString("alerts", "[]"))
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                alerts.add(AlertItem(o.optString("kind", "timer"), o.optString("label", "タイマー"), o.optLong("at", 0L)))
            }
            alerts.sortBy { it.at }
        }
        runCatching {
            val s = JSONArray(prefs.getString("shopping", "[]"))
            for (i in 0 until s.length()) shopping.add(s.getString(i))
        }
    }

    @Synchronized
    private fun save() {
        val a = JSONArray()
        for (item in alerts) {
            a.put(JSONObject().put("kind", item.kind).put("label", item.label).put("at", item.at))
        }
        val s = JSONArray()
        for (item in shopping) s.put(item)
        prefs.edit().putString("alerts", a.toString()).putString("shopping", s.toString()).apply()
    }

    @Synchronized
    fun addAlert(kind: String, label: String, atMs: Long): String {
        val clean = label.trim().ifEmpty { if (kind == "timer") "タイマー" else if (kind == "alarm") "アラーム" else "予定" }.take(80)
        alerts.add(AlertItem(kind, clean, atMs))
        alerts.sortBy { it.at }
        while (alerts.size > 40) alerts.removeAt(alerts.lastIndex)
        save()
        return if (kind == "timer") "${durationText(atMs - System.currentTimeMillis())}のタイマーを始めたよ。"
        else "${whenText(atMs)}に「$clean」を追加したよ。"
    }

    @Synchronized
    fun removeAlert(index: Int) {
        if (index in alerts.indices) {
            alerts.removeAt(index)
            save()
        }
    }

    @Synchronized
    fun popDueAlert(now: Long = System.currentTimeMillis()): AlertItem? {
        val first = alerts.firstOrNull() ?: return null
        return if (first.at <= now) first else null
    }

    @Synchronized
    fun dismissFirstAlert(snooze: Boolean) {
        if (alerts.isEmpty()) return
        val first = alerts.removeAt(0)
        if (snooze) {
            first.at = System.currentTimeMillis() + 300_000L
            alerts.add(first)
            alerts.sortBy { it.at }
        }
        save()
    }

    @Synchronized
    fun timerRemainingSeconds(): List<Int> {
        val now = System.currentTimeMillis()
        return alerts.filter { it.kind == "timer" }
            .map { maxOf(0, ((it.at - now + 999) / 1000).toInt()) }
    }

    @Synchronized
    fun addShopping(item: String): String {
        val clean = item.trim().take(80)
        if (clean.isEmpty()) throw IllegalArgumentException()
        if (!shopping.contains(clean)) {
            shopping.add(clean)
            while (shopping.size > 80) shopping.removeAt(0)
            save()
        }
        return "買い物リストに「$clean」を追加したよ。"
    }

    @Synchronized
    fun agendaSummary(day: String): String {
        val offset = when (day) {
            "today" -> 0
            "tomorrow" -> 1
            "day_after_tomorrow" -> 2
            else -> throw IllegalArgumentException()
        }
        val cal = Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, offset)
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val start = cal.timeInMillis
        val end = start + 86_400_000L
        val items = alerts.filter { it.kind != "timer" && it.at in start until end }
        val dayLabel = when (offset) { 0 -> "今日"; 1 -> "明日"; else -> "明後日" }
        if (items.isEmpty()) return "${dayLabel}の予定はありません。"
        val fmt = SimpleDateFormat("HH:mm", Locale.JAPAN)
        return "${dayLabel}の予定は、" + items.joinToString("、") { "${fmt.format(Date(it.at))} ${it.label}" } + "です。"
    }

    companion object {
        fun durationText(ms: Long): String {
            val total = maxOf(0L, (ms + 999) / 1000)
            val h = total / 3600
            val m = (total % 3600) / 60
            val s = total % 60
            return when {
                h > 0 -> "${h}時間${m}分"
                m > 0 && s > 0 -> "${m}分${s}秒"
                m > 0 -> "${m}分"
                else -> "${s}秒"
            }
        }

        fun whenText(ms: Long): String {
            val fmt = SimpleDateFormat("M/d HH:mm", Locale.JAPAN)
            return fmt.format(Date(ms))
        }
    }
}
