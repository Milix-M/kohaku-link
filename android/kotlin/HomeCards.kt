package jp.kohaku.roomlink

import org.json.JSONArray
import org.json.JSONObject

/** Content stays local to the display. The phone and diagnostic APIs only see the layout. */
internal data class HomeCard(val title: String, val text: String, val updated: Long, val expires: Long) {
    fun visible(now: Long) = expires == 0L || now < expires
}

internal val HomeWidget.question: String
    get() = prompt.ifBlank {
        when (kind) {
            "schedule" -> "今日の予定を時刻順に教えて"
            "list" -> "買い物リストに残っているものを教えて"
            "memo" -> "最近のメモを教えて"
            else -> ""
        }
    }

/** Main thread only. No history, no cross-widget fallback when a slot changes purpose. */
internal class HomeCards(initial: HomeLayout, saved: String?, now: Long) {
    var layout = initial
        private set
    private val cards = mutableMapOf<Int, HomeCard>()
    // A scheduled read consumes its interval even if cancelled or interrupted by a restart.
    private val checked = mutableMapOf<Int, Long>()

    init {
        if (saved != null) runCatching {
            val data = JSONObject(saved)
            if (HomeLayout.parse(data.getJSONObject("layout")) == layout) {
                for (w in layout.widgets.filter { it.acceptsMuse }) {
                    val at = data.optJSONObject("checked")?.optLong(w.slot.toString()) ?: 0L
                    if (w.refreshMinutes > 0 && at > 0L) checked[w.slot] = at
                    val c = data.optJSONObject(w.slot.toString()) ?: continue
                    val card = HomeCard(c.getString("title"), c.getString("text"),
                        c.getLong("updated"), c.getLong("expires"))
                    if (card.visible(now)) cards[w.slot] = card
                }
            }
        }.onFailure { clearAll() }
    }

    fun encode(): String? {
        if (cards.isEmpty() && checked.isEmpty()) return null
        val data = JSONObject().put("layout", layout.toJson())
        if (checked.isNotEmpty()) data.put("checked", JSONObject().apply {
            for ((slot, at) in checked) put(slot.toString(), at)
        })
        for ((slot, card) in cards) data.put(slot.toString(), JSONObject()
            .put("title", card.title).put("text", card.text)
            .put("updated", card.updated).put("expires", card.expires))
        return data.toString()
    }

    fun slots() = JSONArray().apply {
        for (w in layout.widgets) if (w.acceptsMuse)
            put(JSONObject().put("widget", (w.slot + 1).toString()).put("kind", w.kind))
    }

    fun rearrange(next: HomeLayout) {
        val old = cards.toMap()
        val previousChecks = checked.toMap()
        clearAll()
        // Match unchanged slots first, then move a card with its widget exactly once.
        val remaining = layout.widgets.toMutableList()
        fun match(w: HomeWidget, sameSlot: Boolean): Boolean {
            val prior = remaining.firstOrNull {
                (!sameSlot || it.slot == w.slot) && it.kind == w.kind && it.label == w.label && it.prompt == w.prompt
            } ?: return false
            remaining.remove(prior)
            old[prior.slot]?.let { cards[w.slot] = it }
            if (w.refreshMinutes > 0) previousChecks[prior.slot]?.let { checked[w.slot] = it }
            return true
        }
        next.widgets.filterNot { match(it, true) }.forEach { match(it, false) }
        layout = next
    }

    fun get(slot: Int) = cards[slot]
    fun clear(slot: Int) { cards.remove(slot) }
    fun clearAll() {
        cards.clear()
        checked.clear()
    }
    fun expire(now: Long) = cards.entries.removeAll { !it.value.visible(now) }

    /** One overdue card at a time, never a backlog of missed intervals. */
    fun due(now: Long): HomeWidget? = layout.widgets.firstOrNull { w ->
        if (w.refreshMinutes == 0) return@firstOrNull false
        val last = checked[w.slot] ?: cards[w.slot]?.updated ?: return@firstOrNull true
        now < last || now - last >= w.refreshMinutes * 60_000L
    }

    fun markChecked(widget: HomeWidget, now: Long) {
        require(widget in layout.widgets)
        if (widget.refreshMinutes > 0) checked[widget.slot] = now
    }

    fun put(widget: HomeWidget, title: String, text: String, seconds: Int, now: Long) {
        require(widget.acceptsMuse && widget in layout.widgets && seconds in 0..86400)
        require(text.isNotBlank() && text.length <= 400 && title.length <= 48)
        markChecked(widget, now)
        cards[widget.slot] = HomeCard(title.trim(), text.trim(), now,
            if (seconds == 0) 0L else now + seconds * 1000L)
    }
}
