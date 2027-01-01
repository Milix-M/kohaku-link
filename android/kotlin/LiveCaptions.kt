package jp.kohaku.roomlink

import android.content.Context
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Only the latest words from each side. Local ASR may arrive after Muse starts speaking. */
internal class LiveCaptions(c: Context, private val onChanged: () -> Unit) : LinearLayout(c) {
    private fun dp(value: Int) = NativeUi.dp(context, value)

    private inner class Line(name: String, color: Int, fill: Int) : LinearLayout(context) {
        private val heading = TextView(context).apply {
            text = name
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = NativeUi.uiBoldFont(context)
            setPadding(0, dp(2), 0, 0)
        }
        private val words = TextView(context).apply {
            typeface = NativeUi.uiBoldFont(context)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(NativeUi.TEXT_MAIN)
            setLineSpacing(dp(2).toFloat(), 1f)
            includeFontPadding = false
        }
        private var followOnLayout: Boolean? = null
        private val scroll = object : ScrollView(context) {
            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                super.onLayout(changed, l, t, r, b)
                followOnLayout?.let { scrollTo(0, if (it) words.height else 0) }
                followOnLayout = null
            }

            override fun onMeasure(width: Int, height: Int) {
                super.onMeasure(width, MeasureSpec.makeMeasureSpec(
                    minOf(MeasureSpec.getSize(height), dp(88)), MeasureSpec.AT_MOST))
            }
        }

        init {
            orientation = HORIZONTAL
            visibility = GONE
            gravity = Gravity.TOP
            background = NativeUi.rounded(fill, 16, context, NativeUi.BORDER, 1)
            setPadding(dp(13), dp(10), dp(13), dp(10))
            addView(heading, LayoutParams(dp(49), -2))
            scroll.addView(words, FrameLayout.LayoutParams(-1, -2))
            addView(scroll, LayoutParams(0, -2, 1f))
        }

        fun speaker(value: String) {
            if (heading.text != value) heading.text = value
        }

        fun display(value: String, followTail: Boolean) {
            words.text = value
            visibility = if (value.isBlank()) GONE else VISIBLE
            // Keep normal spoken chunks at the top. Follow the latest words of streaming text.
            followOnLayout = followTail
            scroll.requestLayout()
        }
    }

    private val user = Line("あなた", NativeUi.ACCENT_MINT, 0xF018303D.toInt())
    private val muse = Line("Muse", NativeUi.TEXT_ACCENT, 0xF0252146.toInt())
    private val expire = Runnable { clear() }
    private var pinned = false

    init {
        orientation = VERTICAL
        visibility = GONE
        addView(user, LayoutParams(-1, -2))
        addView(muse, LayoutParams(-1, -2).apply { topMargin = dp(6) })
    }

    fun position(callBar: View, inCall: Boolean) {
        val bar = callBar.layoutParams as FrameLayout.LayoutParams
        layoutParams = FrameLayout.LayoutParams(bar.width, -2,
            Gravity.BOTTOM or (if (inCall) Gravity.START else Gravity.END)).apply {
            if (inCall) {
                leftMargin = bar.leftMargin
                bottomMargin = bar.bottomMargin + maxOf(callBar.height, dp(92)) + dp(8)
            } else {
                rightMargin = dp(22)
                bottomMargin = dp(20)
            }
        }
    }

    fun heard(text: String) {
        if (text.isBlank()) return
        user.display(text, true)
        if (!pinned) schedule(15_000L)
        visibility = VISIBLE
        onChanged()
    }

    fun reply(text: String, durationMs: Long, streaming: Boolean = false, local: Boolean = false) {
        if (text.isBlank()) return
        muse.speaker(if (local) "こはく" else "Muse")
        muse.display(text, streaming)
        schedule(durationMs)
        visibility = VISIBLE
        onChanged()
    }

    private fun schedule(delay: Long) {
        removeCallbacks(expire)
        pinned = delay == 0L
        if (!pinned) postDelayed(expire, delay)
    }

    fun clear() {
        removeCallbacks(expire)
        pinned = false
        user.display("", false)
        muse.display("", false)
        visibility = GONE
        onChanged()
    }
}
