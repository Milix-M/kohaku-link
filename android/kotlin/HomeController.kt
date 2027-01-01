package jp.kohaku.roomlink

import android.app.Dialog
import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.util.concurrent.Executor

/**
 * The one-second home clock schedules opt-in reads only while the display is idle.
 * All requests share the same read-only Muse path with manual refresh.
 */
internal class HomeController(
    private val a: Main,
    private val muse: MuseLink,
    private val music: PlaybackControls,
    private val io: Executor
) {
    private val prefs = a.getPreferences(Context.MODE_PRIVATE)
    // Cleared with the pairing, including when a different account takes over.
    private val pairedPrefs = a.getSharedPreferences("museOptions", Context.MODE_PRIVATE)
    private fun manual(layout: HomeLayout) = layout.copy(widgets = layout.widgets.map { it.copy(refreshMinutes = 0) })
    private fun savedLayout() = runCatching {
        HomeLayout.parse(JSONObject(prefs.getString("homeLayout", "{}")!!))
    }.getOrDefault(HomeLayout()).let { if (pairedPrefs.getBoolean("homeAuto", false)) it else manual(it) }
    private val cards = HomeCards(savedLayout(), pairedPrefs.getString("homeCards", null), System.currentTimeMillis())
    private var board: HomeBoard? = null
    private var detail: Dialog? = null
    private var updateDetail: (() -> Unit)? = null
    private var nextPoll = 0L
    private var loading = false
    private var hasMusic = false
    private var hasStatus = false
    private var automatic = false
    private var refreshing: HomeWidget? = null
    private var lastFinished = 0L
    private val failed = mutableSetOf<Int>()

    fun build(actions: LinearLayout, open: (HomeWidget) -> Unit): HomeBoard =
        HomeBoard(a, actions, cards, open).also { board = it; configure() }

    fun snapshot() = savedLayout().toJson()
    fun slots() = cards.slots()
    fun refreshLabels() = board?.refreshCards(refreshing, failed)

    private fun configure() {
        hasMusic = cards.layout.widgets.any { it.kind == "music" }
        hasStatus = cards.layout.widgets.any { it.kind == "status" }
        automatic = cards.layout.widgets.any { it.refreshMinutes > 0 }
        nextPoll = 0L
    }

    fun apply(layout: HomeLayout) {
        cancelRefresh()
        failed.clear()
        cards.rearrange(layout)
        configure()
        pairedPrefs.edit().putBoolean("homeAuto", automatic).apply()
        prefs.edit().putString("homeLayout", layout.toJson().toString()).apply()
        board?.rebuild()
        persist()
    }

    fun onUnpaired() {
        cancelRefresh()
        detail?.dismiss()
        cards.clearAll()
        failed.clear()
        if (automatic) apply(manual(cards.layout)) else persist()
    }

    private fun persist() {
        pairedPrefs.edit().putString("homeCards", cards.encode()).apply()
        refreshLabels()
        updateDetail?.invoke()
    }

    // Null is the existing overlay, retained for configurations without a matching widget.
    fun route(args: JSONObject, title: String, body: String, seconds: Int, clear: Boolean): JSONObject? {
        val target = if (args.has("widget")) {
            val value = args.get("widget")
            require(value is String && value.isNotBlank())
            value.trim()
        } else ""
        if (clear && target.isEmpty() && title.isEmpty()) return null
        val widget = cards.layout.target(target, title) ?: return null
        failed.remove(widget.slot)
        if (clear) clearCard(widget)
        else cards.put(widget, title, body, seconds, System.currentTimeMillis())
        persist()
        return JSONObject().put("widget", (widget.slot + 1).toString()).apply {
            if (clear) put("cleared", true) else put("displayed", true).put("pinned", seconds == 0)
        }
    }

    fun tick(now: Long, visible: Boolean, allowAutomatic: Boolean) {
        if (cards.expire(now)) persist()
        if (automatic && !pairedPrefs.getBoolean("homeAuto", false)) onUnpaired()
        if (visible && automatic && allowAutomatic && refreshing == null && now - lastFinished !in 0L..4999L) {
            cards.due(now)?.let { if (muse.canRefreshWidget) refresh(it, now) }
        }
        if (!visible || (!hasMusic && !hasStatus) || loading || now < nextPoll) return
        nextPoll = now + 5_000L
        loading = true
        val checkMusic = hasMusic
        val checkStatus = hasStatus
        io.execute {
            val musicLine = if (checkMusic) runCatching {
                val data = music.perform("status")
                val song = data.optString("title").ifBlank { "タイトルなし" }
                val artist = if (data.optBoolean("playing")) data.optString("artist") else "一時停止中"
                listOf(song, artist).filter { it.isNotBlank() }.joinToString("\n")
            }.getOrElse { if (runCatching { music.authorized() }.getOrDefault(false)) "再生なし" else "アクセス未許可" } else null
            val volume = if (checkStatus) runCatching { a.echo.volume() }.getOrNull() else null
            a.runOnUiThread {
                loading = false
                if (a.isDestroyed) return@runOnUiThread
                if (volume != null) board?.status(muse.isConnected, volume)
                if (musicLine != null) board?.music(musicLine)
            }
        }
    }

    fun cancelRefresh() {
        if (refreshing == null) return
        refreshing = null
        muse.cancelWidgetRequest()
        refreshLabels()
        updateDetail?.invoke()
    }

    private fun clearCard(widget: HomeWidget) {
        cards.clear(widget.slot)
        // A deliberate clear should stay clear until the next interval.
        cards.markChecked(widget, System.currentTimeMillis())
        failed.remove(widget.slot)
    }

    private fun refresh(widget: HomeWidget, now: Long, result: ((String) -> Unit)? = null) {
        if (refreshing != null || widget.question.isBlank()) return
        refreshing = widget
        failed.remove(widget.slot)
        cards.markChecked(widget, now)
        persist()
        val format = when {
            widget.prompt.isNotEmpty() -> ""
            widget.kind == "schedule" -> "時刻がある予定は「14:00 打ち合わせ」のように、1件ずつ改行してください。"
            widget.kind == "list" -> "項目ごとに改行してください。"
            else -> ""
        }
        val request = "ホーム表示用です。情報の参照だけを行い、変更や端末操作はせず、400文字以内の本文だけで答えてください。$format\n${widget.question}"
        muse.ask("text", request, widget = true) { answer, error ->
            if (refreshing !== widget || a.isDestroyed) return@ask
            refreshing = null
            val finished = System.currentTimeMillis()
            lastFinished = finished
            val problem = if (answer.isBlank()) error.ifBlank { "返答を取得できませんでした" } else error
            if (problem.isNotBlank()) {
                failed.add(widget.slot)
            } else {
                val text = answer.trim().let { if (it.length <= 400) it else it.take(399).trimEnd { c -> c.isHighSurrogate() } + "…" }
                cards.put(widget, widget.title, text, 0, finished)
            }
            persist()
            result?.invoke(problem)
        }
    }

    private fun dp(n: Int) = NativeUi.dp(a, n)

    fun show(widget: HomeWidget, dialog: Dialog, box: LinearLayout, onClose: () -> Unit) {
        if (refreshing != widget) cancelRefresh()
        detail = dialog
        val query = widget.question
        val tone = widget.palette
        fun label(size: Float, bold: Boolean = false) = TextView(a).apply {
            textSize = size
            typeface = if (bold) NativeUi.uiBoldFont(a) else NativeUi.uiFont(a)
            setTextColor(if (bold) tone.ink else tone.accent)
        }
        val title = label(18f, true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            text = widget.title
        }
        val stamp = label(15f).apply { typeface = NativeUi.numFont(a) }
        box.background = tone.surface(dp(20).toFloat())
        box.setPadding(dp(18), dp(12), dp(18), dp(14))
        box.addView(LinearLayout(a).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(NativeUi.IconView(a, widget.kind, tone.accent), dp(22), dp(22))
            addView(title, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(8) })
            addView(stamp, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(14) })
            addView(NativeUi.closeButton(a, tone.ink) { dialog.dismiss() })
        })
        box.addView(View(a).apply { setBackgroundColor(tone.tint) },
            LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(8) })
        val body = label(18f, true).apply { setLineSpacing(dp(6).toFloat(), 1f) }
        val question = label(14f).apply {
            visibility = if (query.isEmpty()) View.GONE else View.VISIBLE
            setPadding(0, dp(14), 0, 0)
        }
        val scroll = ScrollView(a)
        scroll.addView(LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(body)
            addView(question)
        })
        box.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f).apply {
            topMargin = dp(14); bottomMargin = dp(10)
        })
        val clear = NativeUi.pillButton(a, "表示を消す").apply {
            background = NativeUi.rounded(tone.tint, 12, a)
            setTextColor(tone.ink)
        }
        val refreshButton = NativeUi.pillButton(a, "更新").apply {
            background = NativeUi.rounded(tone.accent, 12, a)
            setTextColor(if (widget.kind == "muse") NativeUi.TEXT_DARK else android.graphics.Color.WHITE)
            minWidth = dp(82)
            minHeight = dp(38)
            textSize = 15f
        }
        val status = label(13f)
        box.addView(LinearLayout(a).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(clear)
            addView(status, LinearLayout.LayoutParams(0, -2, 1f).apply {
                leftMargin = dp(10); rightMargin = dp(10)
            })
            if (query.isNotEmpty()) addView(refreshButton)
        })
        fun render() {
            val card = cards.get(widget.slot)
            val pending = refreshing == widget
            refreshButton.text = if (pending) "更新中…" else "更新"
            refreshButton.isEnabled = !pending
            clear.isEnabled = !pending
            status.text = when {
                widget.slot in failed -> "更新できませんでした"
                widget.refreshMinutes > 0 -> "自動更新　${widget.intervalLabel()}"
                else -> ""
            }
            stamp.text = if (card == null) "" else homeTimestamp(card.updated)
            title.text = card?.title?.ifBlank { widget.title } ?: widget.title
            body.text = card?.text ?: if (query.isEmpty())
                "Muse に「ホームの${widget.slot + 1}番に表示して」と頼めます。" else ""
            body.visibility = if (body.text.isEmpty()) View.GONE else View.VISIBLE
            question.text = if (card == null) "Muse への質問\n$query" else "Muse への質問　$query"
            question.textSize = if (card == null) 18f else 14f
            clear.visibility = if (card == null) View.GONE else View.VISIBLE
            scroll.scrollTo(0, 0)
        }
        updateDetail = ::render
        render()
        clear.setOnClickListener { clearCard(widget); persist(); dialog.dismiss() }
        var manualRequest = false
        refreshButton.setOnClickListener {
            if (detail !== dialog || !refreshButton.isEnabled) return@setOnClickListener
            manualRequest = true
            refresh(widget, System.currentTimeMillis()) { error ->
                manualRequest = false
                if (detail === dialog && error.isNotBlank()) status.text = error
            }
        }
        dialog.setOnDismissListener {
            if (detail === dialog) {
                detail = null
                updateDetail = null
                if (manualRequest) cancelRefresh()
            }
            onClose()
        }
        dialog.show()
    }
}
