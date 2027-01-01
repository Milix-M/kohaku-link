package jp.kohaku.roomlink

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

private fun rgb(value: Int) = value or 0xFF000000.toInt()

internal class HomePalette(top: Int, base: Int, text: Int, highlight: Int) {
    val ink = rgb(text)
    val accent = rgb(highlight)
    val tint = (ink and 0xFFFFFF) or 0x16000000
    private val colors = intArrayOf(rgb(top), rgb(base))
    fun surface(radius: Float) = GradientDrawable(GradientDrawable.Orientation.TL_BR, colors).apply {
        cornerRadius = radius
    }
}

internal val HomeWidget.palette: HomePalette
    get() = when (kind) {
        "schedule" -> HomePalette(0xFFFDF6, 0xFFF3E6, 0x302337, 0xB43826)
        "list" -> HomePalette(0xF1FFF7, 0xBBEED9, 0x123D39, 0x096953)
        "memo" -> HomePalette(0xFFF5B9, 0xFFDD80, 0x472E16, 0x87511B)
        "music" -> HomePalette(0xFFDBCB, 0xFF9D9F, 0x401F36, 0x812945)
        "status" -> HomePalette(0x17344E, 0x155868, 0xFFFFFF, 0x92F3DA)
        else -> HomePalette(0x373689, 0x7553B5, 0xFFFFFF, 0xEEE5FF)
    }

internal class HomeTile(c: Context, private val widget: HomeWidget) : LinearLayout(c) {
    private val kind = widget.kind
    private val tone = widget.palette
    private val ink = tone.ink
    private val accent = tone.accent
    private val headInk = if (kind == "schedule") rgb(0xFFFFFF) else accent
    private fun dp(n: Int) = NativeUi.dp(context, n)
    private fun icon(name: String, color: Int) = NativeUi.IconView(context, name, color)
    private fun label(size: Int, color: Int, bold: Boolean = true, digits: Boolean = false) =
        TextView(context).apply {
            typeface = when {
                digits -> NativeUi.numFont(context)
                bold -> NativeUi.uiBoldFont(context)
                else -> NativeUi.uiFont(context)
            }
            setTextColor(color)
            textSize = size.toFloat()
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            maxLines = 1
            gravity = Gravity.CENTER_VERTICAL
        }
    private fun line() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun square(size: Int) = LayoutParams(dp(size), dp(size))
    private fun flex() = LayoutParams(0, -2, 1f)
    private fun row() = LayoutParams(-1, 0, 1f)

    private val title = label(14, headInk)
    private val stamp = label(12, headInk, digits = true)
    private val body = LinearLayout(c).apply {
        orientation = VERTICAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val marker = if (kind == "status") icon("bullet", accent) else icon(kind, headInk)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outline = Path()
    private val fold = Path()
    private val foldSize = dp(22).toFloat()
    private val radius = dp(16).toFloat()
    private var displayed: String? = null
    private var empty = false
    private var level = -1

    init {
        orientation = VERTICAL
        isFocusable = true
        setWillNotDraw(false)
        background = RippleDrawable(ColorStateList.valueOf(0x29272B50), tone.surface(radius), null)
        val header = line().apply {
            setPadding(dp(13), 0, dp(13), 0)
            addView(marker, square(if (kind == "status") 10 else 17))
            addView(title, flex().apply { leftMargin = dp(6) })
            if (widget.refreshMinutes > 0) {
                addView(icon("sync", headInk).apply {
                    contentDescription = "自動更新　${widget.intervalLabel()}"
                }, square(14).apply { leftMargin = dp(4) })
            }
            addView(stamp, LayoutParams(-2, -2).apply { leftMargin = dp(4) })
        }
        title.text = widget.title
        addView(header, LayoutParams(-1, dp(34)).apply { topMargin = dp(if (kind == "schedule") 0 else 5) })
        addView(body, row().apply {
            setMargins(dp(13), dp(3), dp(if (kind == "memo") 18 else 13), dp(10))
        })
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val right = w.toFloat()
        val bottom = h.toFloat()
        outline.reset()
        outline.addRoundRect(0f, 0f, right, bottom, radius, radius, Path.Direction.CW)
        if (kind == "memo") {
            fold.reset()
            fold.moveTo(right - foldSize, bottom)
            fold.lineTo(right, bottom - foldSize)
            fold.lineTo(right, bottom)
            fold.close()
            outline.op(fold, Path.Op.DIFFERENCE)
            fold.reset()
            fold.moveTo(right - foldSize, bottom)
            fold.lineTo(right, bottom - foldSize)
            fold.lineTo(right - foldSize * .7f, bottom - foldSize)
            fold.quadTo(right - foldSize, bottom - foldSize, right - foldSize, bottom - foldSize * .7f)
            fold.close()
        }
    }

    override fun draw(canvas: Canvas) {
        canvas.save()
        canvas.clipPath(outline)
        super.draw(canvas)
        canvas.restore()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        when (kind) {
            "schedule" -> {
                paint.color = rgb(0xDC503C)
                canvas.drawRect(0f, 0f, w, dp(34).toFloat(), paint)
            }
            "memo" -> {
                paint.color = rgb(0xECB249)
                canvas.drawPath(fold, paint)
                paint.color = 0x26A26410
                canvas.drawLine(dp(13).toFloat(), dp(38).toFloat(), w - dp(14), dp(38).toFloat(), paint)
                val note = body.getChildAt(0) as? TextView
                if (note != null && note.lineCount > 1) {
                    for (i in 1 until note.lineCount) {
                        val y = body.top + note.top + note.layout.getLineTop(i) - dp(2).toFloat()
                        canvas.drawLine(dp(13).toFloat(), y, w - dp(18), y, paint)
                    }
                }
            }
            "muse" -> {
                paint.color = 0x208CDFFF
                canvas.drawCircle(w * .93f, h * 1.63f, h * .94f, paint)
                paint.color = 0x28FFCAEC
                canvas.drawCircle(w * 1.05f, h * 1.1f, h * .56f, paint)
                paint.color = 0x9FFFFFFF.toInt()
                canvas.drawCircle(w - dp(36), h - dp(11), 1.6f, paint)
                canvas.drawCircle(w - dp(17), h - dp(29), 2.3f, paint)
            }
            "status" -> if (level >= 0) {
                val pad = dp(14).toFloat()
                val bars = if (widget.wide) 40 else 20
                val step = (w - pad * 2) / bars
                for (i in 0 until bars) {
                    val x = pad + i * step
                    paint.color = if (100 * i < level * bars) accent else 0x36FFFFFF
                    canvas.drawRoundRect(x, h - dp(25), x + step - dp(2), h - pad, 2f, 2f, paint)
                }
            }
        }
    }

    fun display(card: HomeCard?, waiting: Boolean, failed: Boolean) {
        val label = if (kind == "muse" && widget.label.isBlank()) card?.title.orEmpty() else ""
        title.text = label.ifBlank { widget.title }
        stamp.text = when {
            waiting -> "…"
            card != null -> homeTimestamp(card.updated)
            else -> ""
        }
        val message = card?.text ?: when {
            waiting -> "更新中…"
            failed -> "更新できませんでした"
            widget.question.isEmpty() -> "受信待ち"
            widget.refreshMinutes > 0 -> "自動更新待ち"
            widget.label.isNotEmpty() || widget.prompt.isNotEmpty() -> "詳細を開く"
            kind == "schedule" -> "今日の予定"
            kind == "list" -> "買い物リスト"
            else -> "最近のメモ"
        }
        if (displayed == message && empty == (card == null)) return
        displayed = message
        empty = card == null
        body.removeAllViews()
        when {
            empty -> emptyState(message)
            kind == "schedule" -> agenda(message)
            kind == "list" -> shopping(message)
            else -> paragraph(message)
        }
    }

    private fun emptyState(message: String) {
        if (widget.tall) body.addView(icon(kind, accent), square(44).apply { bottomMargin = dp(16) })
        body.addView(line().apply {
            addView(label(if (message.length > 8) 14 else 17, ink).apply {
                text = message
                maxLines = 2
            }, flex())
            addView(icon("open", accent), square(16).apply { leftMargin = dp(4) })
        })
    }

    private fun paragraph(message: String) {
        body.addView(label(if (widget.wide || widget.tall) 18 else 16, ink).apply {
            text = message
            maxLines = if (widget.tall) 7 else 2
            setLineSpacing(dp(4).toFloat(), 1f)
        })
    }

    private fun agenda(message: String) {
        val entries = HomeText.agenda(message) ?: return paragraph(message)
        val tall = widget.tall
        val limit = if (tall) 4 else 2
        val shown = entries.take(limit)
        for ((i, entry) in shown.withIndex()) {
            val time = label(if (tall || widget.wide) 19 else 16, accent, digits = true).apply { text = entry.time }
            val event = label(if (widget.wide) 17 else 15, ink).apply {
                text = entry.title + if (i == limit - 1 && entries.size > limit) "…" else ""
            }
            val info = LinearLayout(context).apply {
                orientation = if (tall) VERTICAL else HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(time, if (tall) LayoutParams(-1, -2) else LayoutParams(dp(if (widget.wide) 66 else 53), -2))
                addView(event, if (tall) LayoutParams(-1, -2) else flex())
            }
            val item = line()
            item.addView(Timeline(context, accent, i > 0, i < shown.lastIndex, tall),
                LayoutParams(dp(16), -1))
            item.addView(info, flex())
            body.addView(item, row())
        }
    }

    private fun shopping(message: String) {
        val items = HomeText.items(message)
        if (items.size < 2) return paragraph(message)
        val limit = if (widget.tall) 6 else 2
        for ((i, entry) in items.take(limit).withIndex()) {
            body.addView(line().apply {
                addView(icon("bullet", accent), square(7).apply { rightMargin = dp(8) })
                addView(label(if (widget.wide) 17 else 16, ink).apply { text = entry }, flex())
                if (i == limit - 1 && items.size > limit) {
                    addView(label(14, accent, digits = true).apply { text = "+${items.size - limit}" })
                }
            }, LayoutParams(-1, dp(30)))
        }
    }

    fun music(message: String) {
        if (displayed == message) return
        displayed = message
        body.removeAllViews()
        val disc = if (widget.tall) 114 else if (widget.wide) 68 else 52
        body.addView(LinearLayout(context).apply {
            orientation = if (widget.tall) VERTICAL else HORIZONTAL
            gravity = Gravity.CENTER
            addView(icon("record", rgb(0xFF846F)), square(disc))
            val track = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                addView(label(if (widget.wide) 20 else 16, ink).apply {
                    text = message.substringBefore('\n')
                    maxLines = if (widget.tall) 2 else 1
                })
                if ('\n' in message) addView(label(14, accent, bold = false).apply {
                    text = message.substringAfter('\n')
                }, LayoutParams(-1, -2).apply { topMargin = dp(3) })
            }
            addView(track, if (widget.tall) LayoutParams(-1, -2).apply { topMargin = dp(16) }
                else flex().apply { leftMargin = dp(10) })
        })
    }

    fun status(connected: Boolean, volume: Int) {
        val connection = if (connected) "Muse  接続中" else "Muse  未接続"
        if (level == volume && title.text == connection) return
        title.text = connection
        marker.alpha = if (connected) 1f else .35f
        level = volume
        body.removeAllViews()
        body.addView(line().apply {
            addView(icon("speaker", accent), square(23).apply { rightMargin = dp(9) })
            addView(label(if (widget.tall) 52 else 31, ink, digits = true).apply {
                text = "$volume%"
                contentDescription = "音量 $volume%"
            })
        }, LayoutParams(-1, -2).apply { bottomMargin = dp(19) })
        invalidate()
    }

    private class Timeline(c: Context, color: Int, val before: Boolean, val after: Boolean, val tall: Boolean) : View(c) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
        override fun onDraw(canvas: Canvas) {
            val x = width * .28f
            val y = height * .5f - if (tall) NativeUi.dp(context, 10) else 0
            paint.alpha = 72
            paint.strokeWidth = 2f
            if (before) canvas.drawLine(x, 0f, x, y, paint)
            if (after) canvas.drawLine(x, y, x, height.toFloat(), paint)
            paint.alpha = 255
            canvas.drawCircle(x, y, x * .79f, paint)
        }
    }
}
