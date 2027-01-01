package jp.kohaku.roomlink

import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.*
import kotlin.math.atan
import kotlin.math.min
import kotlin.math.PI

/** Shared Echo Show 5 native UI styling helpers, custom vector icons (zero emojis), and stylish fonts. */
internal object NativeUi {
    const val BG_PANEL = 0xF0201E3A.toInt()
    const val BG_CARD = 0xB8191834.toInt()
    const val BG_ROW = 0x16FFFFFF
    const val BG_BTN = 0xFF423C64.toInt()
    const val BG_BTN_ON = 0xFF7B62AA.toInt()
    const val BG_DANGER = 0xFF5D344C.toInt()
    const val BORDER = 0x40FFFFFF
    const val TEXT_MAIN = 0xFFFFF6FB.toInt()
    const val TEXT_SUB = 0xFFD9D0EE.toInt()
    const val TEXT_ACCENT = 0xFFFFDEC7.toInt()
    const val TEXT_DARK = 0xFF2B1F3A.toInt()
    const val ACCENT_MINT = 0xFF7AEBD2.toInt()

    @Volatile private var cachedClock: Typeface? = null
    @Volatile private var cachedNum: Typeface? = null
    // Use the device's Japanese sans-serif fallback (Noto Sans CJK on the Echo).
    private val regular by lazy { Typeface.create("sans-serif", Typeface.NORMAL) }
    private val bold by lazy { Typeface.create("sans-serif", Typeface.BOLD) }

    fun clockFont(c: Context): Typeface = cachedClock ?: runCatching {
        Typeface.createFromAsset(c.assets, "fonts/Outfit-Regular.ttf")
    }.getOrElse { Typeface.create("sans-serif-light", Typeface.NORMAL) }.also { cachedClock = it }

    fun numFont(c: Context): Typeface = cachedNum ?: runCatching {
        Typeface.createFromAsset(c.assets, "fonts/Outfit-Medium.ttf")
    }.getOrElse { Typeface.create("sans-serif-medium", Typeface.NORMAL) }.also { cachedNum = it }

    fun uiFont(c: Context): Typeface = regular
    fun uiBoldFont(c: Context): Typeface = bold

    fun dp(c: Context, v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), c.resources.displayMetrics).toInt()

    fun rounded(fill: Int, radiusDp: Int, c: Context, strokeColor: Int = 0, strokeDp: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(c, radiusDp).toFloat()
            if (strokeColor != 0 && strokeDp > 0) setStroke(dp(c, strokeDp), strokeColor)
        }

    fun primaryGradient(radiusDp: Int, c: Context): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFFFFE5C2.toInt(), 0xFFFFBFD4.toInt())
        ).apply {
            cornerRadius = dp(c, radiusDp).toFloat()
        }

    /** Crisp anti-aliased custom Canvas vector icon (no emojis anywhere). */
    class IconView(c: Context, private val kind: String, private val tint: Int = TEXT_MAIN) : View(c) {
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tint
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tint
            style = Paint.Style.FILL
        }
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val s = min(w, h)
            val cx = w * 0.5f; val cy = h * 0.5f
            stroke.strokeWidth = maxOf(1.8f, s * 0.095f)
            when (kind) {
                "record" -> {
                    fill.color = 0xFF27243C.toInt()
                    canvas.drawCircle(cx, cy, s * .49f, fill)
                    stroke.strokeWidth = maxOf(1f, s * .012f)
                    stroke.color = 0x45CDC0E0
                    for (i in 5..10) {
                        val r = s * .045f * i
                        canvas.drawCircle(cx, cy, r, stroke)
                    }
                    fill.color = 0x2FFFFFFF
                    val disc = RectF(s*.02f, s*.02f, s*.98f, s*.98f)
                    for (start in listOf(-72f,108f)) canvas.drawArc(disc, start, 28f, true, fill)
                    fill.color = tint
                    canvas.drawCircle(cx, cy, s * .18f, fill)
                    fill.color = 0xFF221F36.toInt()
                    canvas.drawCircle(cx, cy, s * .045f, fill)
                }
                "speaker" -> {
                    path.reset()
                    path.moveTo(s*.08f, s*.36f)
                    path.lineTo(s*.26f, s*.36f)
                    path.lineTo(s*.51f, s*.14f)
                    path.lineTo(s*.51f, s*.86f)
                    path.lineTo(s*.26f, s*.64f)
                    path.lineTo(s*.08f, s*.64f)
                    path.close()
                    canvas.drawPath(path, fill)
                    for (r in floatArrayOf(s*.21f, s*.38f))
                        canvas.drawArc(cx-r,cy-r,cx+r,cy+r,-40f,80f,false,stroke)
                }
                "open" -> {
                    canvas.drawLine(s*.2f, s*.8f, s*.8f, s*.2f, stroke)
                    canvas.drawLine(s*.25f, s*.2f, s*.8f, s*.2f, stroke)
                    canvas.drawLine(s*.8f, s*.2f, s*.8f, s*.75f, stroke)
                }
                "bullet" -> canvas.drawCircle(cx, cy, s*.42f, fill)
                "wave", "music" -> {
                    val heights = floatArrayOf(0.32f, 0.62f, 0.92f, 0.62f, 0.32f)
                    val bw = s * 0.11f
                    val gap = s * 0.085f
                    val total = bw * 5 + gap * 4
                    var x = cx - total * 0.5f
                    for (hf in heights) {
                        val bh = s * hf
                        canvas.drawRoundRect(x, cy - bh * 0.5f, x + bw, cy + bh * 0.5f, bw * 0.5f, bw * 0.5f, fill)
                        x += bw + gap
                    }
                }
                "schedule" -> {
                    canvas.drawRoundRect(w*.1f, h*.19f, w*.9f, h*.88f, s*.12f, s*.12f, stroke)
                    canvas.drawLine(w*.12f, h*.41f, w*.88f, h*.41f, stroke)
                    for (x in floatArrayOf(.32f, .68f)) canvas.drawLine(w*x,h*.1f,w*x,h*.27f,stroke)
                    canvas.drawCircle(w*.36f, h*.62f, s*.071f, fill)
                }
                "list" -> {
                    for (y in floatArrayOf(.2f, .5f, .8f)) {
                        canvas.drawCircle(w*.14f, h*y, s*.065f, fill)
                        canvas.drawLine(w*.36f, h*y, w*.88f, h*y, stroke)
                    }
                }
                "memo" -> {
                    canvas.drawRoundRect(w*.15f, h*.1f, w*.85f, h*.9f, s*.1f, s*.1f, stroke)
                    canvas.drawLine(w*.33f,h*.38f,w*.67f,h*.38f,stroke)
                    canvas.drawLine(w*.33f,h*.62f,w*.55f,h*.62f,stroke)
                }
                "muse" -> {
                    path.reset()
                    path.moveTo(cx, h*.06f)
                    path.quadTo(w*.57f,h*.43f,w*.94f,cy)
                    path.quadTo(w*.57f,h*.57f,cx,h*.94f)
                    path.quadTo(w*.43f,h*.57f,w*.06f,cy)
                    path.quadTo(w*.43f,h*.43f,cx,h*.06f)
                    canvas.drawPath(path, fill)
                }
                "status" -> {
                    canvas.drawRoundRect(w*.08f,h*.15f,w*.92f,h*.75f,s*.13f,s*.13f,stroke)
                    canvas.drawLine(w*.32f,h*.9f,w*.68f,h*.9f,stroke)
                    canvas.drawCircle(cx, h*.45f, s*.1f, fill)
                }
                "sync" -> {
                    val ring = RectF(.16f*w, .16f*h, .84f*w, .84f*h)
                    for (turn in 0..1) {
                        canvas.drawArc(ring, 198f, 126f, false, stroke)
                        canvas.drawLine(w*.77f, h*.13f, w*.78f, h*.32f, stroke)
                        canvas.drawLine(w*.78f, h*.32f, w*.59f, h*.32f, stroke)
                        canvas.rotate(180f, cx, cy)
                    }
                }
                "timer" -> {
                    val r = s * 0.34f
                    canvas.drawCircle(cx, cy + s * 0.05f, r, stroke)
                    canvas.drawLine(cx - s * 0.11f, cy - r - s * 0.07f, cx + s * 0.11f, cy - r - s * 0.07f, stroke)
                    canvas.drawLine(cx, cy + s * 0.05f, cx, cy - r * 0.45f, stroke)
                    canvas.drawLine(cx, cy + s * 0.05f, cx + r * 0.48f, cy + s * 0.05f, stroke)
                }
                "call" -> {
                    // Clean voice-ring acoustic icon
                    canvas.drawCircle(cx, cy, s * 0.11f, fill)
                    val r1 = s * 0.24f
                    val r2 = s * 0.39f
                    val rect1 = RectF(cx - r1, cy - r1, cx + r1, cy + r1)
                    val rect2 = RectF(cx - r2, cy - r2, cx + r2, cy + r2)
                    canvas.drawArc(rect1, -48f, 96f, false, stroke)
                    canvas.drawArc(rect1, 132f, 96f, false, stroke)
                    canvas.drawArc(rect2, -48f, 96f, false, stroke)
                    canvas.drawArc(rect2, 132f, 96f, false, stroke)
                }
                "video" -> {
                    canvas.drawRoundRect(w*.08f, h*.24f, w*.63f, h*.76f, s*.08f, s*.08f, stroke)
                    path.reset()
                    path.moveTo(w*.63f, h*.45f)
                    path.lineTo(w*.90f, h*.28f)
                    path.lineTo(w*.90f, h*.72f)
                    path.lineTo(w*.63f, h*.55f)
                    path.close()
                    canvas.drawPath(path, stroke)
                }
                "camera" -> {
                    val left = cx - s * 0.38f; val right = cx + s * 0.38f
                    val top = cy - s * 0.24f; val bottom = cy + s * 0.32f
                    canvas.drawRoundRect(left, top, right, bottom, s * 0.10f, s * 0.10f, stroke)
                    path.reset()
                    path.moveTo(cx - s * 0.17f, top)
                    path.lineTo(cx - s * 0.11f, top - s * 0.12f)
                    path.lineTo(cx + s * 0.11f, top - s * 0.12f)
                    path.lineTo(cx + s * 0.17f, top)
                    canvas.drawPath(path, stroke)
                    canvas.drawCircle(cx, (top + bottom) * 0.5f, s * 0.15f, stroke)
                }
                "play" -> {
                    path.reset()
                    path.moveTo(cx - s * 0.20f, cy - s * 0.30f)
                    path.lineTo(cx + s * 0.30f, cy)
                    path.lineTo(cx - s * 0.20f, cy + s * 0.30f)
                    path.close()
                    canvas.drawPath(path, fill)
                }
                "stop" -> {
                    val half = s * 0.26f
                    canvas.drawRoundRect(cx - half, cy - half, cx + half, cy + half, s * 0.08f, s * 0.08f, fill)
                }
                "close" -> {
                    val d = s * 0.25f
                    canvas.drawLine(cx - d, cy - d, cx + d, cy + d, stroke)
                    canvas.drawLine(cx + d, cy - d, cx - d, cy + d, stroke)
                }
                "more" -> {
                    val r = s * 0.085f
                    val step = s * 0.26f
                    canvas.drawCircle(cx - step, cy, r, fill)
                    canvas.drawCircle(cx, cy, r, fill)
                    canvas.drawCircle(cx + step, cy, r, fill)
                }
                "dot" -> {
                    canvas.drawCircle(cx, cy, s * 0.32f, fill)
                }
            }
        }
    }

    fun icon(c: Context, kind: String, sizeDp: Int, tint: Int = TEXT_MAIN): IconView =
        IconView(c, kind, tint).apply {
            layoutParams = LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp))
        }

    fun closeButton(c: Context, tint: Int = TEXT_MAIN, onClick: () -> Unit): FrameLayout =
        FrameLayout(c).apply {
            val sz = dp(c, 34)
            minimumWidth = sz; minimumHeight = sz
            background = rounded((tint and 0xFFFFFF) or 0x18000000, 17, c)
            contentDescription = "閉じる"
            isClickable = true; isFocusable = true
            addView(IconView(c, "close", tint), FrameLayout.LayoutParams(dp(c, 18), dp(c, 18), Gravity.CENTER))
            setOnClickListener { onClick() }
        }

    fun pillButton(c: Context, text: String, primary: Boolean = false, radiusDp: Int = 12): TextView =
        TextView(c).apply {
            this.text = text
            setTextColor(if (primary) TEXT_DARK else TEXT_MAIN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = uiBoldFont(c)
            gravity = Gravity.CENTER
            background = if (primary) primaryGradient(radiusDp, c) else rounded(BG_BTN, radiusDp, c, 0x26FFFFFF, 1)
            setPadding(dp(c, 11), dp(c, 5), dp(c, 11), dp(c, 5))
            minHeight = dp(c, 32)
            isClickable = true
            isFocusable = true
        }

    fun iconPillButton(c: Context, iconKind: String, text: String, primary: Boolean = false, radiusDp: Int = 12): LinearLayout {
        val fg = if (primary) TEXT_DARK else TEXT_MAIN
        return LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = if (primary) primaryGradient(radiusDp, c) else rounded(BG_BTN, radiusDp, c, 0x26FFFFFF, 1)
            setPadding(dp(c, 12), dp(c, 6), dp(c, 13), dp(c, 6))
            minimumHeight = dp(c, 32)
            isClickable = true; isFocusable = true
            addView(IconView(c, iconKind, fg), LinearLayout.LayoutParams(dp(c, 15), dp(c, 15)).apply { rightMargin = dp(c, 6) })
            addView(TextView(c).apply {
                this.text = text
                setTextColor(fg)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = uiBoldFont(c)
            })
        }
    }

    fun toggleButton(c: Context, initial: Boolean, onToggle: (Boolean) -> Unit): TextView {
        var state = initial
        return TextView(c).apply {
            fun paint() {
                text = if (state) "オン" else "オフ"
                setTextColor(TEXT_MAIN)
                background = rounded(if (state) BG_BTN_ON else BG_BTN, 10, c, 0x26FFFFFF, 1)
            }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = uiBoldFont(c)
            gravity = Gravity.CENTER
            setPadding(dp(c, 12), dp(c, 4), dp(c, 12), dp(c, 4))
            minWidth = dp(c, 52)
            minHeight = dp(c, 28)
            paint()
            setOnClickListener {
                state = !state
                paint()
                onToggle(state)
            }
        }
    }

    fun rowContainer(c: Context, label: String, vararg rightViews: View): LinearLayout =
        LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(BG_ROW, 10, c)
            setPadding(dp(c, 10), dp(c, 4), dp(c, 8), dp(c, 4))
            minimumHeight = dp(c, 35)
            addView(TextView(c).apply {
                text = label
                setTextColor(TEXT_MAIN)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = uiFont(c)
                isSingleLine = true
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            for (v in rightViews) {
                val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                lp.leftMargin = dp(c, 5)
                addView(v, lp)
            }
        }

    /** Compact single-line horizontal slider row (fits in 36dp instead of 68dp). */
    fun sliderRow(c: Context, label: String, initial: Int, seek: SeekBar = SeekBar(c), onCommit: (Int, SeekBar, TextView) -> Unit): LinearLayout {
        val pct = TextView(c).apply {
            text = "$initial%"
            setTextColor(TEXT_ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = numFont(c)
            gravity = Gravity.END
            minWidth = dp(c, 36)
        }
        seek.apply {
            max = 100; progress = initial
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) { pct.text = "$p%" }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) { onCommit(progress, this@apply, pct) }
            })
        }
        return LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(BG_ROW, 10, c)
            setPadding(dp(c, 10), dp(c, 3), dp(c, 10), dp(c, 3))
            minimumHeight = dp(c, 35)
            addView(TextView(c).apply {
                text = label
                setTextColor(TEXT_MAIN)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = uiFont(c)
            })
            addView(seek, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(c, 6); rightMargin = dp(c, 4)
            })
            addView(pct)
        }
    }

    fun spinner(c: Context, items: List<String>, selectedIndex: Int, onSelect: (Int) -> Unit): Spinner =
        Spinner(c).apply {
            background = rounded(0xFF3A3559.toInt(), 9, c, 0x30FFFFFF, 1)
            setPadding(dp(c, 7), dp(c, 3), dp(c, 7), dp(c, 3))
            minimumHeight = dp(c, 28)
            val adapter = object : ArrayAdapter<String>(c, android.R.layout.simple_spinner_item, items) {
                override fun getView(pos: Int, cv: View?, parent: android.view.ViewGroup): View {
                    return (super.getView(pos, cv, parent) as TextView).apply {
                        setTextColor(TEXT_MAIN)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        typeface = uiFont(c)
                    }
                }
                override fun getDropDownView(pos: Int, cv: View?, parent: android.view.ViewGroup): View {
                    return (super.getDropDownView(pos, cv, parent) as TextView).apply {
                        setTextColor(TEXT_MAIN)
                        setBackgroundColor(0xFF2B2748.toInt())
                        setPadding(dp(c, 12), dp(c, 9), dp(c, 12), dp(c, 9))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        typeface = uiFont(c)
                    }
                }
            }
            this.adapter = adapter
            setSelection(selectedIndex.coerceIn(0, maxOf(0, items.size - 1)), false)
            var previous = selectedItemPosition
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    if (pos == previous) return
                    previous = pos
                    onSelect(pos)
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }

    fun editField(c: Context, hint: String, value: String = "", password: Boolean = false): EditText =
        EditText(c).apply {
            this.hint = hint
            setHintTextColor(0x99D9D0EE.toInt())
            setTextColor(TEXT_MAIN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = uiFont(c)
            setText(value)
            background = rounded(0xFF161731.toInt(), 9, c, 0x40FFFFFF, 1)
            setPadding(dp(c, 10), dp(c, 6), dp(c, 10), dp(c, 6))
            minimumHeight = dp(c, 34)
            isSingleLine = true
            if (password) {
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
        }

    /** 4-edge glowing voice state indicator (listening / thinking / speaking / muted). */
    class SignalFrameView(c: Context) : View(c) {
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private var currentColor: Int = 0
        private var mutedOnly: Boolean = false

        fun setState(state: String, dimmed: Boolean) {
            mutedOnly = state == "muted"
            currentColor = when (state) {
                "listening" -> 0xFF64F6DC.toInt()
                "thinking" -> 0xFFFFC169.toInt()
                "speaking" -> 0xFFFF9DC8.toInt()
                "muted" -> 0xFFEC7587.toInt()
                else -> 0
            }
            alpha = if (currentColor == 0) 0f else if (dimmed) 0.55f else 1f
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            if (currentColor == 0) return
            val w = width.toFloat(); val h = height.toFloat()
            if (mutedOnly) {
                strokePaint.color = currentColor
                strokePaint.strokeWidth = dp(context, 4).toFloat()
                canvas.drawLine(0f, strokePaint.strokeWidth / 2f, w, strokePaint.strokeWidth / 2f, strokePaint)
                return
            }
            glowPaint.color = (currentColor and 0x00FFFFFF) or 0x44000000
            glowPaint.strokeWidth = dp(context, 16).toFloat()
            canvas.drawRect(0f, 0f, w, h, glowPaint)
            strokePaint.color = currentColor
            strokePaint.strokeWidth = dp(context, 5).toFloat()
            val inset = strokePaint.strokeWidth / 2f
            canvas.drawRect(inset, inset, w - inset, h - inset, strokePaint)
        }
    }

    /** 3-second wake sensitivity calibration graph (bars, threshold line, score dots). */
    class TuneGraphView(c: Context) : View(c) {
        val levels = ArrayList<Float>()
        val points = ArrayList<Pair<Int, Float>>()
        var threshold: Float = 1f
        private val barPaint = Paint().apply { color = 0xFF655A83.toInt() }
        private val linePaint = Paint().apply { color = 0xFFFFCD91.toInt(); strokeWidth = 3f }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val bgPaint = Paint().apply { color = 0xFF181732.toInt() }

        fun clear() {
            levels.clear(); points.clear(); invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            canvas.drawRoundRect(0f, 0f, w, h, 16f, 16f, bgPaint)
            for (i in levels.indices) {
                val x = i * w / 150f
                val tall = min(h * 0.62f, maxOf(3f, levels[i] * 920f))
                canvas.drawRect(x, h - tall, x + 3f, h, barPaint)
            }
            fun yOf(score: Float): Float = (h / 2f - (h - 16f) * atan(score / 6f) / PI.toFloat()).coerceIn(6f, h - 6f)
            val ty = yOf(threshold)
            canvas.drawLine(0f, ty, w, ty, linePaint)
            for ((idx, sc) in points) {
                dotPaint.color = if (sc >= threshold) 0xFF8DF5D9.toInt() else 0xFFFFB8CB.toInt()
                val px = min(w - 10f, idx * w / 150f)
                canvas.drawCircle(px, yOf(sc), 8f, dotPaint)
            }
        }
    }
}
