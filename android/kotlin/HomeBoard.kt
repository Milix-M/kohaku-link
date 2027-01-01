package jp.kohaku.roomlink

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Clock, menu and widgets share one burn-in offset, independent of the Live2D canvas. */
internal class HomeBoard(
    c: Context, private val actions: LinearLayout, private val cards: HomeCards,
    private val onOpen: (HomeWidget) -> Unit
) : LinearLayout(c) {
    companion object { const val WIDTH_DP = 440 }

    private fun dp(v: Int) = NativeUi.dp(context, v)
    private val tiles = mutableMapOf<HomeWidget, HomeTile>()
    private val date = TextView(c).apply {
        setTextColor(NativeUi.TEXT_MAIN)
        typeface = NativeUi.uiBoldFont(c)
        includeFontPadding = false
        letterSpacing = 0.035f
        setShadowLayer(8f, 0f, 2f, 0xAA101139.toInt())
    }
    private val clock = TextView(c).apply {
        setTextColor(NativeUi.TEXT_MAIN)
        typeface = NativeUi.clockFont(c)
        letterSpacing = -0.035f
        includeFontPadding = false
        setShadowLayer(14f, 0f, 3f, 0xAA101139.toInt())
    }
    private var dateText = ""

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        rebuild()
    }

    fun setClock(day: String, time: String) {
        dateText = day
        val stacked = cards.layout.widgets.isNotEmpty() && clock.visibility == VISIBLE
        val formatted = if (stacked) day.replaceFirst(' ', '\n') else day
        if (date.text != formatted) date.text = formatted
        if (clock.text != time) clock.text = time
    }

    fun rebuild() {
        for (v in listOf(date, clock, actions)) (v.parent as? ViewGroup)?.removeView(v)
        removeAllViews()
        tiles.clear()
        val config = cards.layout
        val grid = config.widgets.isNotEmpty()
        val rows = if (config.widgets.any { it.slot >= 2 || it.tall }) 2 else 1
        setPadding(dp(if (grid) 28 else 42), dp(15), dp(12), dp(15))
        date.visibility = if (config.date) VISIBLE else GONE
        date.textSize = if (grid) 16f else 17f
        clock.visibility = if (config.clock == "hidden") GONE else VISIBLE
        clock.textSize = when {
            config.clock == "compact" -> 44f
            grid -> 68f
            else -> 82f
        }
        setClock(dateText, clock.text.toString())
        if (!grid) {
            addView(date, LayoutParams(-2, -2))
            addView(clock, LayoutParams(-2, -2).apply { topMargin = dp(-2) })
            addView(actions, LayoutParams(-2, -2).apply { topMargin = dp(14) })
            return
        }

        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(clock, LayoutParams(-2, -2))
            if (config.date && clock.visibility == VISIBLE) {
                addView(View(context).apply { setBackgroundColor(0x66FFFFFF) },
                    LayoutParams(dp(1), dp(35)).apply { setMargins(dp(16), 0, dp(15), 0) })
            }
            addView(date, LayoutParams(0, -2, 1f))
            addView(actions, LayoutParams(-2, -2))
        }, LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        val gap = dp(10)
        val rowHeight = dp(when {
            rows == 1 -> 136
            config.clock == "large" -> 121
            else -> 133
        })
        val width = dp(WIDTH_DP) - paddingLeft - paddingRight
        val column = (width - gap) / 2
        val surface = FrameLayout(context)
        for (widget in config.widgets) {
            val x = widget.slot % 2 * (column + gap)
            val y = widget.slot / 2 * (rowHeight + gap)
            val w = if (widget.wide || x > 0) width - x else column
            val h = if (widget.tall) 2 * rowHeight + gap else rowHeight
            val tile = HomeTile(context, widget)
            tile.setOnClickListener { onOpen(widget) }
            surface.addView(tile, FrameLayout.LayoutParams(w, h).apply {
                leftMargin = x
                topMargin = y
            })
            tiles[widget] = tile
        }
        addView(surface, LayoutParams(-1, rows * rowHeight + (rows - 1) * gap))
        refreshCards()
    }

    fun refreshCards(refreshing: HomeWidget? = null, failed: Set<Int> = emptySet()) {
        for ((widget, tile) in tiles) if (widget.acceptsMuse) {
            tile.display(cards.get(widget.slot), refreshing == widget, widget.slot in failed)
        }
    }

    fun status(connected: Boolean, volume: Int) =
        tiles.entries.firstOrNull { it.key.kind == "status" }?.value?.status(connected, volume)

    fun music(message: String) =
        tiles.entries.firstOrNull { it.key.kind == "music" }?.value?.music(message)
}

internal fun homeTimestamp(time: Long): String {
    val day = SimpleDateFormat("yyyyMMdd", Locale.JAPAN)
    val then = Date(time)
    val pattern = if (day.format(then) == day.format(Date())) "HH:mm" else "M/d"
    return SimpleDateFormat(pattern, Locale.JAPAN).format(then)
}
