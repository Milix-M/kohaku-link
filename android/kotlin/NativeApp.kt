package jp.kohaku.roomlink

import android.Manifest
import android.animation.ObjectAnimator
import android.app.AlertDialog
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.util.Base64
import android.util.TypedValue
import android.view.*
import android.view.animation.DecelerateInterpolator
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors
import kotlin.math.*

/**
 * Pure Android Native Kohaku Link application (WebView-free).
 * Designed for Echo Show 5 (960x480 / 787x393dp, ARMv7, ~1 GB RAM):
 *  - OpenGL ES 2.0 Live2D bust-up + Lake scene
 *  - 4-thread ARMv7 NEON chibi-tts + chibi-asr JNI
 *  - Outfit + Zen Maru Gothic typography, custom Canvas vector icons (zero emojis)
 *  - Synchronized chunked live captions (no history dialog clutter)
 *  - Every dialog strictly sized within 754x368dp so nothing clips
 */
internal class NativeApp(private val a: Main) : NativeHost {
    private val ui = Handler(Looper.getMainLooper())
    private val io = Executors.newFixedThreadPool(3)
    private val prefs by lazy { a.getPreferences(Context.MODE_PRIVATE) }
    private val store by lazy { KohakuStore(a) }
    private val muse by lazy { MuseLink(a) }
    private val speech by lazy {
        SpeechEngine(
            a.assets,
            { a.echo.gainDb() },
            { mouth ->
                live2d.mouthOpen = mouth
                live2d.speakingNow = mouth > 0.04f
            },
            { synthBusy ->
                live2d.throttleAsr = synthBusy
            }
        )
    }
    private val voiceLoop by lazy { VoiceLoop(a) }
    private val camera by lazy {
        CameraTracker(a) { x, y, nearby ->
            live2d.setLookTarget(x, y)
            if (nearby && inQuietHours()) {
                ui.post { triggerNearbyWake() }
            }
        }
    }

    // Core views
    private lateinit var root: FrameLayout
    private lateinit var live2d: Live2DView
    private lateinit var standbyCol: LinearLayout
    private lateinit var dateView: TextView
    private lateinit var clockView: TextView
    private lateinit var upcomingChip: TextView
    private lateinit var voiceBtn: LinearLayout
    private lateinit var voiceHintView: TextView
    private lateinit var stopReplyBtn: FrameLayout
    private lateinit var moreBtn: FrameLayout
    private lateinit var subtitleView: TextView
    private lateinit var museCard: LinearLayout
    private lateinit var museCardBody: TextView
    private lateinit var callBar: LinearLayout
    private lateinit var callPhaseView: TextView
    private lateinit var menuOverlay: FrameLayout
    private lateinit var menuInput: EditText
    private lateinit var menuCallBtn: LinearLayout
    private lateinit var menuPhotoBtn: LinearLayout
    private lateinit var menuMicBtn: LinearLayout
    private lateinit var menuStatusView: TextView
    private lateinit var dockMuseDot: View
    private lateinit var dimmerView: View
    private lateinit var signalFrame: NativeUi.SignalFrameView

    // Active state
    private var museState: MuseLink.State? = null
    private var activeDialog: Dialog? = null
    private var menuOpen = false
    private var busy = false
    private var listening = false
    private var inCall = false
    private var callSpeaking = false
    private var callEpoch = 0
    private var nearbyUntil = 0L
    private var lastDriftMinute = -1
    private var dimmerDark = false
    private var dimmerAnim: ObjectAnimator? = null
    private var captionHideTask: Runnable? = null
    private var cardHideTask: Runnable? = null
    private var followTurnsLeft = 0
    private var sessionDeadline = 0L
    private var ringingAlert: Dialog? = null
    private var cameraEnabled = true
    private var hardwareMuted = false
    private var activeTuneGraph: NativeUi.TuneGraphView? = null
    private var activeTuneResult: TextView? = null

    private val muteReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            syncMuteState()
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (!a.isDestroyed) {
                tickClockAndState()
                ui.postDelayed(this, 1000L)
            }
        }
    }

    // Settings helpers (compatible with existing SharedPreferences keys)
    private var voiceIndex: Int
        get() = prefs.getInt("nativeVoice", 0).coerceIn(0, 1)
        set(v) { prefs.edit().putInt("nativeVoice", v.coerceIn(0, 1)).apply() }
    private var speakReplies: Boolean
        get() = prefs.getBoolean("nativeSpeak", true)
        set(v) { prefs.edit().putBoolean("nativeSpeak", v).apply() }
    private var cuesEnabled: Boolean
        get() = prefs.getBoolean("nativeCues", true)
        set(v) { prefs.edit().putBoolean("nativeCues", v).apply() }
    private var edgeEnabled: Boolean
        get() = prefs.getBoolean("nativeEdge", true)
        set(v) { prefs.edit().putBoolean("nativeEdge", v).apply(); updateSignalFrame("") }
    private var quietEnabled: Boolean
        get() = prefs.getBoolean("nativeQuiet", true)
        set(v) { prefs.edit().putBoolean("nativeQuiet", v).apply(); updateDimmer() }
    private var showPlans: Boolean
        get() = prefs.getBoolean("nativePlans", false)
        set(v) { prefs.edit().putBoolean("nativePlans", v).apply(); tickClockAndState() }
    private var skyMode: String
        get() = prefs.getString("nativeSky", "auto") ?: "auto"
        set(v) { prefs.edit().putString("nativeSky", v).apply(); tickClockAndState() }
    private var wakeEnabled: Boolean
        get() = prefs.getBoolean("wakeEnabled", true)
        set(v) {
            prefs.edit().putBoolean("wakeEnabled", v).apply()
            voiceLoop.wakeEnabled = v
            WakeService.sync(a)
            if (v && !busy && !inCall && a.foreground) voiceLoop.startWake() else if (!v) voiceLoop.stop()
            updateStandbyHint()
        }
    private var wakeThreshold: Float
        get() = prefs.getFloat("wakeThreshold", 1f)
        set(v) {
            val c = v.coerceIn(-3f, 9f)
            prefs.edit().putFloat("wakeThreshold", c).apply()
            voiceLoop.threshold = c.toDouble()
            WakeService.sync(a)
        }
    private var listenLimitSec: Int
        get() = prefs.getInt("nativeListenSec", 9)
        set(v) { prefs.edit().putInt("nativeListenSec", v).apply(); voiceLoop.listenTimeoutSec = v }
    private var followEnabled: Boolean
        get() = prefs.getBoolean("nativeFollow", false)
        set(v) { prefs.edit().putBoolean("nativeFollow", v).apply() }
    private var followMinutes: Int
        get() = prefs.getInt("nativeFollowMin", 0)
        set(v) { prefs.edit().putInt("nativeFollowMin", v).apply() }
    private var followSilenceSec: Int
        get() = prefs.getInt("nativeFollowSilence", 15)
        set(v) { prefs.edit().putInt("nativeFollowSilence", v).apply() }

    override fun onCreate() {
        cameraEnabled = prefs.getBoolean("nativeCamera", true)
        buildLayout()
        a.setContentView(root)
        wireCallbacks()
        WakeService.watch(a, muteReceiver)
        speech.warmAsync()
        requestInitialPermissions()
        tickClockAndState()
        ui.postDelayed(ticker, 1000L)
    }

    override fun onResume() {
        live2d.onResume()
        syncMuteState()
        muse.resume()
        voiceLoop.threshold = wakeThreshold.toDouble()
        voiceLoop.wakeEnabled = wakeEnabled
        voiceLoop.listenTimeoutSec = listenLimitSec
        if (WakeService.takeWake() && !hardwareMuted) {
            ui.postDelayed({ beginVoiceTurn(follow = false) }, 250L)
        } else if (wakeEnabled && !hardwareMuted && !inCall && !busy) {
            voiceLoop.startWake()
        }
        if (cameraEnabled) {
            ui.postDelayed({ if (a.foreground && cameraEnabled) camera.start() }, 900L)
        }
        updateDimmer()
    }

    override fun onPause() {
        live2d.onPause()
        cancelTurn(silent = true)
        if (inCall) endMuseCall(null)
        voiceLoop.stop()
        camera.stop()
        muse.pause()
        dismissActiveDialog()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        runCatching { a.unregisterReceiver(muteReceiver) }
        voiceLoop.stop()
        camera.stop()
        speech.shutdown()
        muse.shutdown()
        live2d.releaseNative()
        io.shutdownNow()
    }

    override fun onWindowFocusChanged(focus: Boolean) {
        if (focus) syncMuteState()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        if (code == 8) {
            muse.onPermissionResult()
            return
        }
        if (a.has(Manifest.permission.RECORD_AUDIO) && wakeEnabled && !hardwareMuted) {
            voiceLoop.startWake()
        }
        if (a.has(Manifest.permission.CAMERA) && cameraEnabled) {
            camera.start()
        }
        updateStandbyHint()
    }

    override fun onBackPressed(): Boolean {
        if (activeDialog?.isShowing == true) {
            activeDialog?.dismiss()
            activeDialog = null
            return true
        }
        if (menuOpen) {
            setMenuOpen(false)
            return true
        }
        if (inCall) {
            endMuseCall("通話を終了しました")
            return true
        }
        if (busy || listening) {
            cancelTurn(silent = false)
            return true
        }
        return true
    }

    private fun requestInitialPermissions() {
        val ask = ArrayList<String>()
        if (!a.has(Manifest.permission.RECORD_AUDIO)) ask.add(Manifest.permission.RECORD_AUDIO)
        if (!a.has(Manifest.permission.CAMERA)) ask.add(Manifest.permission.CAMERA)
        if (ask.isNotEmpty()) a.requestPermissions(ask.toArray(arrayOf()), 4)
    }

    private fun dp(v: Int) = NativeUi.dp(a, v)

    private fun buildLayout() {
        root = FrameLayout(a).apply { setBackgroundColor(0xFF171730.toInt()) }

        // 0. Live2D bust-up + Lake background
        live2d = Live2DView(a)
        root.addView(live2d, FrameLayout.LayoutParams(-1, -1))

        // 1. Standby left HUD (clean: date, Outfit clock, optional upcoming chip, waveform voice pill)
        standbyCol = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(42), dp(18), dp(12), dp(18))
        }
        dateView = TextView(a).apply {
            setTextColor(NativeUi.TEXT_MAIN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = NativeUi.uiFont(a)
            letterSpacing = 0.04f
            setShadowLayer(8f, 0f, 2f, 0xAA101139.toInt())
        }
        clockView = TextView(a).apply {
            setTextColor(NativeUi.TEXT_MAIN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 82f)
            typeface = NativeUi.clockFont(a)
            letterSpacing = -0.02f
            includeFontPadding = false
            setShadowLayer(14f, 0f, 3f, 0xAA101139.toInt())
        }
        upcomingChip = TextView(a).apply {
            setTextColor(NativeUi.TEXT_MAIN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = NativeUi.uiFont(a)
            background = NativeUi.rounded(0x88242440.toInt(), 16, a)
            setPadding(dp(12), dp(5), dp(12), dp(5))
            isSingleLine = true
            visibility = View.GONE
        }

        val voiceRow = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        voiceHintView = TextView(a).apply {
            text = "「ねぇ、こはく」と呼んでね"
            setTextColor(NativeUi.TEXT_MAIN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = NativeUi.uiFont(a)
        }
        voiceBtn = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = NativeUi.rounded(0xCC1B1B3E.toInt(), 22, a, 0x48FFFFFF, 1)
            setPadding(dp(14), dp(8), dp(16), dp(8))
            minimumHeight = dp(40)
            isClickable = true; isFocusable = true
            addView(NativeUi.IconView(a, "wave", NativeUi.TEXT_MAIN),
                LinearLayout.LayoutParams(dp(19), dp(19)).apply { rightMargin = dp(10) })
            addView(voiceHintView)
            setOnClickListener { onVoiceButtonTap() }
        }
        stopReplyBtn = FrameLayout(a).apply {
            background = NativeUi.rounded(0xCC1B1B3E.toInt(), 21, a, 0x48FFFFFF, 1)
            minimumWidth = dp(40); minimumHeight = dp(40)
            visibility = View.GONE
            isClickable = true; isFocusable = true
            addView(NativeUi.IconView(a, "stop", 0xFFFFD2E0.toInt()),
                FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
            setOnClickListener { cancelTurn(silent = false) }
        }
        moreBtn = FrameLayout(a).apply {
            background = NativeUi.rounded(0xCC1B1B3E.toInt(), 21, a, 0x48FFFFFF, 1)
            minimumWidth = dp(42); minimumHeight = dp(40)
            isClickable = true; isFocusable = true
            addView(NativeUi.IconView(a, "more", NativeUi.TEXT_MAIN),
                FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            setOnClickListener { setMenuOpen(true) }
        }
        voiceRow.addView(voiceBtn)
        voiceRow.addView(stopReplyBtn, LinearLayout.LayoutParams(dp(40), dp(40)).apply { leftMargin = dp(8) })
        voiceRow.addView(moreBtn, LinearLayout.LayoutParams(dp(42), dp(40)).apply { leftMargin = dp(8) })

        standbyCol.addView(dateView)
        standbyCol.addView(clockView, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(-2) })
        standbyCol.addView(upcomingChip, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10) })
        standbyCol.addView(voiceRow, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(16) })
        root.addView(standbyCol, FrameLayout.LayoutParams(dp(440), -1, Gravity.START))

        // 2. Live reply subtitle card (bottom right, synced with TTS playback start)
        subtitleView = TextView(a).apply {
            setTextColor(NativeUi.TEXT_MAIN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = NativeUi.uiBoldFont(a)
            gravity = Gravity.CENTER
            setLineSpacing(dp(4).toFloat(), 1f)
            background = NativeUi.rounded(0xEC1F1C40.toInt(), 20, a, 0x40FFFFFF, 1)
            setPadding(dp(18), dp(11), dp(18), dp(11))
            maxWidth = dp(470)
            visibility = View.GONE
        }
        root.addView(subtitleView, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            rightMargin = dp(22); bottomMargin = dp(20)
        })

        // 3. Muse display/notification card (top right)
        museCardBody = TextView(a).apply {
            setTextColor(NativeUi.TEXT_MAIN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = NativeUi.uiFont(a)
            setPadding(dp(14), dp(8), dp(14), dp(12))
        }
        museCard = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            background = NativeUi.rounded(0xF023223F.toInt(), 18, a, 0x40FFFFFF, 1)
            visibility = View.GONE
            addView(LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(6), dp(8), dp(4))
                addView(TextView(a).apply {
                    text = "Muse"
                    setTextColor(NativeUi.TEXT_ACCENT)
                    typeface = NativeUi.numFont(a)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(NativeUi.closeButton(a) { museCard.visibility = View.GONE })
            })
            addView(museCardBody)
        }
        root.addView(museCard, FrameLayout.LayoutParams(dp(370), -2, Gravity.TOP or Gravity.END).apply {
            topMargin = dp(16); rightMargin = dp(20)
        })

        // 4. Muse Realtime Call bar (bottom left)
        callPhaseView = TextView(a).apply {
            setTextColor(NativeUi.TEXT_ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = NativeUi.uiFont(a)
        }
        callBar = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            background = NativeUi.rounded(0xF223223F.toInt(), 18, a, 0x40FFFFFF, 1)
            setPadding(dp(14), dp(11), dp(14), dp(11))
            visibility = View.GONE
            addView(LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(a).apply {
                    text = "Muse 通話"
                    setTextColor(NativeUi.TEXT_MAIN)
                    typeface = NativeUi.uiBoldFont(a)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                    setPadding(0, 0, dp(10), 0)
                })
                addView(callPhaseView)
            })
            addView(LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                val barge = NativeUi.pillButton(a, "割り込む", primary = false).apply {
                    setOnClickListener { bargeInMuseCall() }
                }
                val end = NativeUi.pillButton(a, "通話を終了", primary = true).apply {
                    setOnClickListener { endMuseCall("通話を終了しました") }
                }
                addView(barge, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
                addView(end, LinearLayout.LayoutParams(0, -2, 1f))
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(9) })
        }
        root.addView(callBar, FrameLayout.LayoutParams(dp(390), -2, Gravity.BOTTOM or Gravity.START).apply {
            leftMargin = dp(28); bottomMargin = dp(20)
        })

        // 5. Streamlined Menu Overlay (zero emojis, no caption history button, fits cleanly in 393dp height)
        menuOverlay = FrameLayout(a).apply {
            visibility = View.GONE
            setOnClickListener { setMenuOpen(false) }
        }
        val menuPanel = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            background = NativeUi.rounded(0xF221203D.toInt(), 22, a, 0x42FFFFFF, 1)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            isClickable = true
        }
        val menuHeader = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(a).apply {
                text = "こはく"
                setTextColor(NativeUi.TEXT_MAIN)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                typeface = NativeUi.uiBoldFont(a)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(NativeUi.closeButton(a) { setMenuOpen(false) })
        }

        val shortcuts = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        fun shortcutBtn(iconKind: String, title: String, onClick: () -> Unit): LinearLayout =
            LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = NativeUi.rounded(0x14FFFFFF, 13, a, 0x26FFFFFF, 1)
                setPadding(dp(6), dp(9), dp(6), dp(9))
                isClickable = true; isFocusable = true
                addView(NativeUi.IconView(a, iconKind, NativeUi.TEXT_MAIN),
                    LinearLayout.LayoutParams(dp(20), dp(20)).apply { bottomMargin = dp(4) })
                addView(TextView(a).apply {
                    text = title
                    setTextColor(NativeUi.TEXT_MAIN)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = NativeUi.uiBoldFont(a)
                    gravity = Gravity.CENTER
                })
                setOnClickListener { onClick() }
            }
        val timerBtn = shortcutBtn("timer", "タイマー") { showTimersDialog() }
        menuCallBtn = shortcutBtn("call", "通話") { setMenuOpen(false); startMuseCall() }
        menuPhotoBtn = shortcutBtn("camera", "写真") { setMenuOpen(false); openPhotoDialog() }
        shortcuts.addView(timerBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(7) })
        shortcuts.addView(menuCallBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(7) })
        shortcuts.addView(menuPhotoBtn, LinearLayout.LayoutParams(0, -2, 1f))

        val inputRow = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = NativeUi.rounded(0x800E102A.toInt(), 13, a, 0x48FFFFFF, 1)
            setPadding(dp(12), dp(2), dp(6), dp(2))
        }
        menuInput = EditText(a).apply {
            hint = "Muse に聞く"
            setHintTextColor(0x99DDD6ED.toInt())
            setTextColor(NativeUi.TEXT_MAIN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = NativeUi.uiFont(a)
            background = null
            isSingleLine = true
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, _, _ -> submitTypedInput(); true }
        }
        val sendBtn = TextView(a).apply {
            text = "送信"
            setTextColor(NativeUi.TEXT_ACCENT)
            typeface = NativeUi.uiBoldFont(a)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            setOnClickListener { submitTypedInput() }
        }
        inputRow.addView(menuInput, LinearLayout.LayoutParams(0, -2, 1f))
        inputRow.addView(sendBtn)

        menuMicBtn = NativeUi.iconPillButton(a, "wave", "話しかける", primary = true, radiusDp = 20).apply {
            minimumHeight = dp(40)
            setOnClickListener { setMenuOpen(false); onVoiceButtonTap() }
        }
        menuStatusView = TextView(a).apply {
            text = "「ねぇ、こはく」と呼んでね"
            setTextColor(NativeUi.TEXT_SUB)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = NativeUi.uiFont(a)
            gravity = Gravity.CENTER
        }

        menuPanel.addView(menuHeader)
        menuPanel.addView(shortcuts, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        menuPanel.addView(inputRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        menuPanel.addView(menuMicBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(9) })
        menuPanel.addView(menuStatusView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })

        val dock = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = NativeUi.rounded(0xEE1F1C40.toInt(), 22, a, 0x40FFFFFF, 1)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            isClickable = true
        }
        val dockSettings = TextView(a).apply {
            text = "設定"
            setTextColor(NativeUi.TEXT_MAIN)
            typeface = NativeUi.uiBoldFont(a)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(14), dp(7), dp(14), dp(7))
            setOnClickListener { showUnifiedSettingsDialog(0) }
        }
        dockMuseDot = NativeUi.IconView(a, "dot", NativeUi.ACCENT_MINT).apply {
            visibility = View.GONE
        }
        val dockMuseWrap = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(7), dp(14), dp(7))
            isClickable = true; isFocusable = true
            addView(dockMuseDot, LinearLayout.LayoutParams(dp(9), dp(9)).apply { rightMargin = dp(5) })
            addView(TextView(a).apply {
                text = "Muse"
                setTextColor(NativeUi.TEXT_ACCENT)
                typeface = NativeUi.numFont(a)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            })
            setOnClickListener { showMuseDialog() }
        }
        val dockPhone = TextView(a).apply {
            text = "スマホ設定"
            setTextColor(NativeUi.TEXT_MAIN)
            typeface = NativeUi.uiBoldFont(a)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(14), dp(7), dp(14), dp(7))
            setOnClickListener { showPhoneQrDialog() }
        }
        dock.addView(dockSettings)
        dock.addView(dockMuseWrap)
        dock.addView(dockPhone)

        menuOverlay.addView(menuPanel, FrameLayout.LayoutParams(dp(410), -2, Gravity.START or Gravity.TOP).apply {
            leftMargin = dp(28); topMargin = dp(22)
        })
        menuOverlay.addView(dock, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.BOTTOM).apply {
            leftMargin = dp(96); bottomMargin = dp(12)
        })
        root.addView(menuOverlay, FrameLayout.LayoutParams(-1, -1))

        // 6. Quiet hours smooth dimmer overlay (non-interactive, smooth 1.1s transition)
        dimmerView = View(a).apply {
            setBackgroundColor(0xA80A0B25.toInt())
            alpha = 0f
            isClickable = false
        }
        root.addView(dimmerView, FrameLayout.LayoutParams(-1, -1))

        // 7. 4-edge voice state frame
        signalFrame = NativeUi.SignalFrameView(a)
        root.addView(signalFrame, FrameLayout.LayoutParams(-1, -1))
    }

    private fun wireCallbacks() {
        a.echo.setListener(object : EchoPlatform.Listener {
            override fun onBrightnessResult(message: String) {
                showSubtitle(message, 4500L)
            }
            override fun onStateChanged() {}
        })
        a.echo.phone.setCallbacks(object : PhoneSetup.Listener {
            override fun onQrReady(url: String) { updatePhoneQr(url) }
            override fun onProposal(summary: String, isMuseToken: Boolean) { showPhoneConfirm(summary) }
            override fun onSaved(isMuseToken: Boolean) {
                dismissActiveDialog()
                showSubtitle(if (isMuseToken) "Muse トークンを保存しました" else "設定を保存しました", 5000L)
                if (isMuseToken) showMuseDialog()
            }
            override fun onError(message: String) {
                dismissActiveDialog()
                showSubtitle(message, 6000L)
            }
            override fun onClosed() {}
        }, object : PhoneSetup.TokenSink {
            override fun validToken(value: String) = muse.validToken(value)
            override fun saveToken(value: String) = muse.saveToken(value)
        })

        muse.listener = object : MuseLink.Listener {
            override fun onStateChanged(state: MuseLink.State) {
                museState = state
                dockMuseDot.visibility = if (state.connected) View.VISIBLE else View.GONE
                menuCallBtn.alpha = if (state.connected) 1f else 0.45f
                menuPhotoBtn.alpha = if (state.connected) 1f else 0.45f
                menuInput.hint = if (state.paired && state.provider == "muse") "Muse に聞く" else "例　3分のタイマー"
                if (state.pairing && activeDialog == null) showMuseDialog()
            }
            override fun onCallEvent(event: String, text: String) {
                handleMuseCallEvent(event, text)
            }
            override suspend fun onDeviceSkill(name: String, args: JSONObject): JSONObject {
                return executeMuseSkill(name, args)
            }
        }

        voiceLoop.listener = object : VoiceLoop.Listener {
            override fun onWakeDetected() {
                if (busy || inCall || hardwareMuted) return
                setMenuOpen(false)
                val ms = museState ?: muse.currentState()
                if (ms.directCall && ms.connected) {
                    startMuseCall()
                } else {
                    beginVoiceTurn(follow = false)
                }
            }
            override fun onListenTick(secondsLeft: Int) {
                if (listening) updateStandbyHint("聞いているよ ・ ${secondsLeft}秒")
            }
            override fun onUtterance(pcm16k: ShortArray) {
                listening = false
                if (cuesEnabled) speech.playCue("sent")
                handleUtterance(pcm16k)
            }
            override fun onListenEnded(reason: String) {
                listening = false
                followTurnsLeft = 0
                sessionDeadline = 0L
                a.echo.duck(false)
                live2d.busyFps = false
                updateSignalFrame("")
                if (cuesEnabled) speech.playCue("end")
                showSubtitle(reason, 2800L)
                updateStandbyHint()
                updateDimmer()
            }
            override fun onTuneFrame(level: Float, score: Float?) {
                val g = activeTuneGraph ?: return
                g.levels.add(level)
                if (score != null) g.points.add(g.levels.size - 1 to score)
                g.invalidate()
                if (g.levels.size == 50 || g.levels.size == 100) {
                    activeTuneResult?.text = "呼びかけてね　あと${3 - g.levels.size / 50}秒"
                }
            }
            override fun onTuneFinished() {
                val g = activeTuneGraph ?: return
                val peak = g.points.maxOfOrNull { it.second }
                activeTuneResult?.text = if (peak != null) {
                    (if (peak >= g.threshold) "検知" else "未検知") + String.format(Locale.US, "　最高スコア %.2f", peak)
                } else "声を検出できませんでした"
            }
        }
    }

    // ---- Standby Clock / Dimmer / Alerts ----

    private fun inQuietHours(): Boolean {
        if (!quietEnabled) return false
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return h >= 23 || h < 7
    }

    private fun triggerNearbyWake() {
        nearbyUntil = SystemClock.elapsedRealtime() + 15_000L
        updateDimmer()
    }

    private fun updateDimmer() {
        val now = SystemClock.elapsedRealtime()
        val shouldDim = inQuietHours() && !menuOpen && !busy && !listening && !inCall &&
            activeDialog == null && subtitleView.visibility != View.VISIBLE && now >= nearbyUntil
        if (shouldDim == dimmerDark) return
        dimmerDark = shouldDim
        dimmerAnim?.cancel()
        val target = if (shouldDim) 1f else 0f
        dimmerAnim = ObjectAnimator.ofFloat(dimmerView, "alpha", dimmerView.alpha, target).apply {
            duration = if (shouldDim) 1200L else 1100L
            interpolator = DecelerateInterpolator()
            start()
        }
    }

    private fun updateSignalFrame(state: String) {
        signalFrame.setState(if (edgeEnabled) state else "", dimmerDark)
    }

    private fun tickClockAndState() {
        val now = Date()
        val cal = Calendar.getInstance()
        dateView.text = SimpleDateFormat("M月d日 EEEE", Locale.JAPAN).format(now)
        clockView.text = SimpleDateFormat("HH:mm", Locale.JAPAN).format(now)

        val hr = cal.get(Calendar.HOUR_OF_DAY)
        live2d.skyPhase = when (skyMode) {
            "day", "sunset", "night" -> skyMode
            else -> if (hr in 7..15) "day" else if (hr >= 19 || hr < 5) "night" else "sunset"
        }

        val min = cal.get(Calendar.MINUTE)
        if (min != lastDriftMinute) {
            lastDriftMinute = min
            standbyCol.animate()
                .translationX(round(sin(min * 2.0) * 6.0).toFloat())
                .translationY(round(cos(min * 2.0) * 6.0).toFloat())
                .setDuration(4000L).start()
        }

        val next = store.alerts.firstOrNull()
        if (showPlans && next != null) {
            upcomingChip.visibility = View.VISIBLE
            upcomingChip.text = if (next.kind == "timer") {
                "タイマー　残り ${KohakuStore.durationText(next.at - System.currentTimeMillis())}"
            } else {
                "${KohakuStore.whenText(next.at)}　${next.label}"
            }
        } else {
            upcomingChip.visibility = View.GONE
        }

        if (ringingAlert == null && a.foreground) {
            store.popDueAlert()?.let { showAlarmRingDialog(it) }
        }
        updateDimmer()
    }

    private fun syncMuteState() {
        val muted = WakeService.muted(a)
        if (muted == hardwareMuted) return
        hardwareMuted = muted
        if (muted) {
            muse.muted()
            if (inCall) endMuseCall("本体のマイクはオフ")
            cancelTurn(silent = true)
            voiceLoop.stop()
            updateSignalFrame("muted")
        } else {
            updateSignalFrame("")
            if (wakeEnabled && a.foreground && !busy && !inCall) voiceLoop.startWake()
        }
        updateStandbyHint()
    }

    private fun setMenuOpen(open: Boolean) {
        menuOpen = open
        menuOverlay.visibility = if (open) View.VISIBLE else View.GONE
        standbyCol.visibility = if (open || inCall) View.INVISIBLE else View.VISIBLE
        if (!open) menuInput.clearFocus()
        updateDimmer()
    }

    private fun updateStandbyHint(custom: String? = null) {
        val txt = custom ?: when {
            hardwareMuted -> "本体のマイクはオフ"
            speech.speaking -> "割り込んで話す"
            busy -> "考えています…"
            listening -> "聞いているよ"
            wakeEnabled -> "「ねぇ、こはく」と呼んでね"
            else -> "話しかける"
        }
        voiceHintView.text = txt
        menuStatusView.text = txt
        stopReplyBtn.visibility = if (speech.speaking) View.VISIBLE else View.GONE
    }

    // ---- Synchronized Live Subtitle ----

    private fun showSubtitle(text: String, durationMs: Long) {
        captionHideTask?.let { ui.removeCallbacks(it) }
        captionHideTask = null
        subtitleView.text = text
        subtitleView.visibility = View.VISIBLE
        updateDimmer()
        if (durationMs > 0L) {
            val task = Runnable {
                subtitleView.visibility = View.GONE
                updateDimmer()
            }
            captionHideTask = task
            ui.postDelayed(task, durationMs)
        }
    }

    private fun hideSubtitle() {
        captionHideTask?.let { ui.removeCallbacks(it) }
        captionHideTask = null
        subtitleView.visibility = View.GONE
        updateDimmer()
    }

    // ---- Voice Turn & Speech ----

    private fun onVoiceButtonTap() {
        if (hardwareMuted) {
            showSubtitle("本体のマイクがオフだよ。", 3500L)
            return
        }
        if (speech.speaking) {
            speech.stop()
            hideSubtitle()
            busy = false
            beginVoiceTurn(follow = false)
            return
        }
        if (busy || listening) {
            cancelTurn(silent = false)
            return
        }
        beginVoiceTurn(follow = false)
    }

    private fun beginVoiceTurn(follow: Boolean) {
        if (hardwareMuted || inCall || busy) return
        if (!a.has(Manifest.permission.RECORD_AUDIO)) {
            a.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 4)
            return
        }
        if (!follow) {
            if (followEnabled) {
                sessionDeadline = if (followMinutes > 0) SystemClock.elapsedRealtime() + followMinutes * 60_000L else 0L
                followTurnsLeft = if (sessionDeadline > 0L) Int.MAX_VALUE else 5
            } else {
                sessionDeadline = 0L; followTurnsLeft = 0
            }
        }
        listening = true
        live2d.busyFps = true
        a.echo.duck(true)
        updateSignalFrame("listening")
        if (!follow) {
            if (cuesEnabled) speech.playCue("ready")
            live2d.playPose("smile", "listen", 0.7f)
        }
        updateStandbyHint("聞いているよ")
        updateDimmer()
        voiceLoop.suppress(if (follow) 300L else 240L)
        voiceLoop.startListen(if (follow) followSilenceSec else listenLimitSec)
    }

    private fun cancelTurn(silent: Boolean) {
        listening = false
        busy = false
        followTurnsLeft = 0
        sessionDeadline = 0L
        speech.stop()
        muse.stopRequests()
        live2d.busyFps = false
        live2d.throttleAsr = false
        live2d.stopPose()
        a.echo.duck(false)
        hideSubtitle()
        updateSignalFrame("")
        if (!silent && cuesEnabled) speech.playCue("end")
        if (wakeEnabled && !hardwareMuted && a.foreground && !inCall) {
            voiceLoop.suppress(500L)
            voiceLoop.startWake()
        } else {
            voiceLoop.stop()
        }
        updateStandbyHint()
        updateDimmer()
    }

    private fun submitTypedInput() {
        val q = menuInput.text.toString().trim()
        if (q.isEmpty() || busy || inCall) return
        menuInput.setText("")
        setMenuOpen(false)
        handleTextTurn(q, fromVoice = false)
    }

    private fun handleUtterance(pcm16k: ShortArray) {
        busy = true
        live2d.busyFps = true
        updateSignalFrame("thinking")
        updateStandbyHint("内容を確認中…")
        val ms = museState ?: muse.currentState()

        if (ms.paired && ms.provider == "muse" && ms.voice) {
            updateStandbyHint("Muse に聞いています…")
            live2d.playPose("thinking", "tilt", 0.5f)
            val le = ByteArray(pcm16k.size * 2)
            for (i in pcm16k.indices) {
                le[i * 2] = (pcm16k[i].toInt() and 0xFF).toByte()
                le[i * 2 + 1] = ((pcm16k[i].toInt() ushr 8) and 0xFF).toByte()
            }
            val b64 = Base64.encodeToString(le, Base64.NO_WRAP)
            muse.ask("audio", "", b64) { reply, error ->
                if (!busy) return@ask
                if (error.isNotEmpty()) finishTurnError(error)
                else speakReply(reply, fromVoice = true)
            }
            return
        }

        updateStandbyHint("音声を文字にしています…")
        live2d.throttleAsr = true
        io.execute {
            val heard = LocalSpeech.transcribe(a.assets, pcm16k).orEmpty().trim()
            ui.post {
                live2d.throttleAsr = false
                if (!busy) return@post
                if (heard.isEmpty()) {
                    finishTurnError("聞き取れませんでした。")
                } else {
                    handleTextTurn(heard, fromVoice = true)
                }
            }
        }
    }

    private fun handleTextTurn(line: String, fromVoice: Boolean, imageBase64: String = "") {
        busy = true
        live2d.busyFps = true
        a.echo.duck(true)
        updateSignalFrame("thinking")

        if (imageBase64.isEmpty() && KohakuPolicy.isEndRequest(line)) {
            speakReply("またね！", fromVoice = false)
            return
        }
        if (imageBase64.isEmpty() && KohakuPolicy.isMuseCallRequest(line)) {
            cancelTurn(silent = true)
            startMuseCall()
            return
        }

        val ms = museState ?: muse.currentState()
        if (imageBase64.isNotEmpty() || (ms.paired && ms.provider == "muse")) {
            updateStandbyHint("Muse に聞いています…")
            live2d.playPose("thinking", "tilt", 0.5f)
            val verb = if (imageBase64.isNotEmpty()) "image" else "text"
            muse.ask(verb, line, imageBase64) { reply, error ->
                if (!busy) return@ask
                if (error.isNotEmpty()) finishTurnError(error)
                else speakReply(reply, fromVoice = fromVoice)
            }
            return
        }

        io.execute {
            val localAns = runLocalCommand(line)
            if (localAns != null) {
                ui.post { if (busy) speakReply(localAns, fromVoice = fromVoice) }
                return@execute
            }
            if (ms.provider == "openai") {
                val aiAns = runCatching { a.echo.online.answerOpenAi(line) }.getOrElse { it.message }
                ui.post {
                    if (!busy) return@post
                    if (!aiAns.isNullOrBlank()) speakReply(aiAns, fromVoice = fromVoice)
                    else speakReply("時刻、タイマー、音量などを頼んでね。", fromVoice = fromVoice)
                }
                return@execute
            }
            ui.post { if (busy) speakReply("時刻、タイマー、音量などを頼んでね。", fromVoice = fromVoice) }
        }
    }

    private fun runLocalCommand(line: String): String? {
        KohakuPolicy.parseSwitchCommand(line)?.let { (dev, on) ->
            return runCatching { a.echo.online.controlSwitch(dev, on) }.getOrElse { it.message ?: "操作できませんでした。" }
        }
        val act = KohakuPolicy.parseLocalAction(line) ?: return null
        val st = a.echo.status()
        return when (act) {
            is KohakuPolicy.LocalAction.Time -> "今は${SimpleDateFormat("H時m分", Locale.JAPAN).format(Date())}だよ。"
            is KohakuPolicy.LocalAction.StartTimer -> store.addAlert("timer", "タイマー", System.currentTimeMillis() + act.seconds * 1000L)
            is KohakuPolicy.LocalAction.SetVolume -> {
                val v = a.echo.volumePercent(act.percent)
                if (v < 0) "音量を変更できませんでした。" else "音量を${v}パーセントにしたよ。"
            }
            is KohakuPolicy.LocalAction.DeltaVolume -> {
                val v = a.echo.volumePercent((st.optInt("volume") + act.delta).coerceIn(0, 100))
                if (v < 0) "音量を変更できませんでした。" else "音量を${v}パーセントにしたよ。"
            }
            is KohakuPolicy.LocalAction.SetBrightness -> a.echo.setBrightnessPercent(act.percent)
            is KohakuPolicy.LocalAction.DeltaBrightness -> a.echo.setBrightnessPercent((st.optInt("brightness") + act.delta).coerceIn(0, 100))
            is KohakuPolicy.LocalAction.AutoLight -> {
                a.echo.autoLight(act.enabled)
                if (act.enabled) "部屋の明るさに合わせるね。" else "自動調光を止めたよ。"
            }
            is KohakuPolicy.LocalAction.Volume -> "今の音量は${st.optInt("volume")}パーセントだよ。"
            is KohakuPolicy.LocalAction.Brightness -> "明るさは${st.optInt("brightness")}パーセントだよ。"
            is KohakuPolicy.LocalAction.Ram -> "空きメモリは${st.optLong("free")}メガバイトだよ。"
            is KohakuPolicy.LocalAction.Network -> if (st.optBoolean("network")) "ネットワークに接続しているよ。" else "ネットワークはオフラインだよ。"
            is KohakuPolicy.LocalAction.Mic -> if (hardwareMuted) "マイクはミュート中だよ。" else "マイクは使えるよ。"
            is KohakuPolicy.LocalAction.Health -> {
                val up = st.optLong("uptime")
                "起動してから${up / 3600}時間${(up / 60) % 60}分。空きメモリは${st.optLong("free")}メガバイトだよ。"
            }
            is KohakuPolicy.LocalAction.Invalid -> act.message
        }
    }

    private fun speakReply(text: String, fromVoice: Boolean) {
        val clean = text.trim()
        if (clean.isEmpty()) { finishTurnError("返事を取得できませんでした。"); return }
        val pose = KohakuPolicy.pose(clean)

        if (!speakReplies) {
            showSubtitle(clean, 8500L)
            live2d.playPose(pose.expression, pose.gesture)
            finishTurnDone(fromVoice)
            return
        }

        val parts = KohakuPolicy.sentences(clean)
        updateStandbyHint("声を準備中…")
        speech.speak(parts, voiceIndex,
            onChunkStart = { chunk, idx ->
                if (!busy) return@speak
                updateSignalFrame("speaking")
                updateStandbyHint("割り込んで話す")
                showSubtitle(chunk, 0L)
                if (idx == 0) live2d.playPose(pose.expression, pose.gesture)
            },
            onComplete = { lastChunk, failed ->
                if (!busy) return@speak
                if (failed) showSubtitle(clean, 10_000L)
                else if (lastChunk.isNotEmpty()) showSubtitle(lastChunk, 7000L)
                finishTurnDone(fromVoice)
            })
    }

    private fun finishTurnError(message: String) {
        busy = false
        followTurnsLeft = 0
        sessionDeadline = 0L
        live2d.busyFps = false
        a.echo.duck(false)
        updateSignalFrame("")
        showSubtitle(message, 6500L)
        if (wakeEnabled && !hardwareMuted && a.foreground && !inCall) {
            voiceLoop.suppress(500L)
            voiceLoop.startWake()
        }
        updateStandbyHint()
        updateDimmer()
    }

    private fun finishTurnDone(fromVoice: Boolean) {
        busy = false
        live2d.busyFps = false
        a.echo.duck(false)
        updateSignalFrame("")
        val canFollow = fromVoice && followEnabled && followTurnsLeft > 0 &&
            (sessionDeadline == 0L || SystemClock.elapsedRealtime() < sessionDeadline) &&
            !hardwareMuted && a.foreground && !menuOpen && activeDialog == null
        if (canFollow) {
            if (followTurnsLeft != Int.MAX_VALUE) followTurnsLeft--
            beginVoiceTurn(follow = true)
            return
        }
        followTurnsLeft = 0
        sessionDeadline = 0L
        if (fromVoice && cuesEnabled) speech.playCue("end")
        if (wakeEnabled && !hardwareMuted && a.foreground && !inCall) {
            voiceLoop.suppress(550L)
            voiceLoop.startWake()
        }
        updateStandbyHint()
        updateDimmer()
    }

    // ---- Muse Realtime Call ----

    private fun startMuseCall() {
        if (inCall || busy || hardwareMuted) return
        val ms = museState ?: muse.currentState()
        if (!ms.connected) {
            showSubtitle("Muse の接続を確認してください", 4500L)
            return
        }
        voiceLoop.stop()
        speech.stop()
        hideSubtitle()
        inCall = true
        callSpeaking = false
        callEpoch++
        standbyCol.visibility = View.INVISIBLE
        callBar.visibility = View.VISIBLE
        callPhaseView.text = "接続中…"
        live2d.busyFps = true
        a.echo.duck(true)
        updateSignalFrame("thinking")
        updateDimmer()
        muse.startCall(ms.callMinutes) { error ->
            if (inCall) endMuseCall(if (error.isNotEmpty()) error else "通話を終了しました")
        }
    }

    private fun handleMuseCallEvent(event: String, text: String) {
        if (!inCall) return
        when (event) {
            "ready" -> {
                if (cuesEnabled) speech.playCue("ready")
                callPhaseView.text = "聞いているよ"
                updateSignalFrame("listening")
            }
            "count" -> if (!callSpeaking) {
                callPhaseView.text = if (text == "0") "聞いているよ" else "あと ${text} 秒"
            }
            "thinking" -> if (!callSpeaking) {
                callPhaseView.text = "考えています"
                updateSignalFrame("thinking")
            }
            "caption" -> if (!callSpeaking && !speakReplies) {
                showSubtitle(text, 9000L)
            }
            "say" -> {
                val ep = callEpoch
                val pose = KohakuPolicy.pose(text)
                if (!speakReplies) {
                    showSubtitle(text, 12_000L)
                    live2d.playPose(pose.expression, pose.gesture)
                    muse.playedCallSpeech()
                    callPhaseView.text = "聞いているよ"
                    updateSignalFrame("listening")
                    return
                }
                callSpeaking = true
                callPhaseView.text = "声を準備中…"
                val parts = KohakuPolicy.sentences(text)
                speech.speak(parts, voiceIndex,
                    onChunkStart = { chunk, idx ->
                        if (!inCall || ep != callEpoch) return@speak
                        callPhaseView.text = "話しています"
                        updateSignalFrame("speaking")
                        showSubtitle(chunk, 0L)
                        if (idx == 0) live2d.playPose(pose.expression, pose.gesture)
                    },
                    onComplete = { lastChunk, failed ->
                        if (!inCall || ep != callEpoch) return@speak
                        callSpeaking = false
                        if (failed) showSubtitle(text, 12_000L)
                        else if (lastChunk.isNotEmpty()) showSubtitle(lastChunk, 8000L)
                        muse.playedCallSpeech()
                        callPhaseView.text = "聞いているよ"
                        updateSignalFrame("listening")
                    })
            }
        }
    }

    private fun bargeInMuseCall() {
        if (!inCall) return
        callEpoch++
        callSpeaking = false
        speech.stop()
        hideSubtitle()
        muse.interruptCall()
        callPhaseView.text = "聞いているよ"
        updateSignalFrame("listening")
    }

    private fun endMuseCall(message: String?) {
        if (!inCall) return
        inCall = false
        callSpeaking = false
        callEpoch++
        speech.stop()
        muse.stopRequests()
        callBar.visibility = View.GONE
        standbyCol.visibility = if (menuOpen) View.INVISIBLE else View.VISIBLE
        live2d.busyFps = false
        live2d.stopPose()
        a.echo.duck(false)
        updateSignalFrame("")
        if (cuesEnabled) speech.playCue("end")
        if (!message.isNullOrEmpty()) showSubtitle(message, 4500L)
        if (wakeEnabled && !hardwareMuted && a.foreground) {
            voiceLoop.suppress(700L)
            voiceLoop.startWake()
        }
        updateStandbyHint()
        updateDimmer()
    }

    // ---- Muse Device Skills ----

    private fun executeMuseSkill(name: String, args: JSONObject): JSONObject {
        fun reqInt(key: String, lo: Int, hi: Int): Int {
            val v = args.optInt(key, Int.MIN_VALUE)
            if (v !in lo..hi) throw IllegalArgumentException()
            return v
        }
        fun reqStr(key: String, maxLen: Int): String {
            val s = args.optString(key, "").trim()
            if (s.isEmpty() || s.length > maxLen) throw IllegalArgumentException()
            return s
        }
        return when (name) {
            "time" -> JSONObject()
                .put("local", SimpleDateFormat("yyyy/M/d HH:mm:ss", Locale.JAPAN).format(Date()))
                .put("timezone", TimeZone.getDefault().id)
            "status" -> {
                val st = a.echo.status()
                JSONObject()
                    .put("brightness", st.optInt("brightness"))
                    .put("volume", st.optInt("volume"))
                    .put("microphone", st.optBoolean("microphone"))
            }
            "volume" -> {
                val actual = a.echo.volumePercent(reqInt("percent", 0, 100))
                if (actual < 0) throw IllegalStateException()
                JSONObject().put("percent", actual)
            }
            "brightness" -> {
                if (!a.echo.canWriteSettings()) throw IllegalStateException()
                val res = a.echo.setBrightnessPercent(reqInt("percent", 0, 100))
                if (!res.contains("したよ")) throw IllegalStateException()
                JSONObject().put("percent", a.echo.displayBrightness())
            }
            "timer" -> {
                val sec = reqInt("seconds", 1, 86400)
                store.addAlert("timer", "タイマー", System.currentTimeMillis() + sec * 1000L)
                JSONObject().put("seconds", sec).put("started", true)
            }
            "timers" -> JSONObject().put("seconds", JSONArray(store.timerRemainingSeconds()))
            "agenda" -> JSONObject().put("summary", store.agendaSummary(reqStr("day", 32)))
            "shopping" -> JSONObject().put("note", store.addShopping(reqStr("item", 80)))
            "weather" -> JSONObject().put("forecast", "端末の天気表示は無効です。")
            "display", "notify" -> {
                val txt = reqStr("text", if (name == "notify") 160 else 240)
                val announce = name == "notify" && !busy && !listening && !inCall && !inQuietHours() && speakReplies
                ui.post {
                    museCardBody.text = txt
                    museCard.visibility = View.VISIBLE
                    cardHideTask?.let { ui.removeCallbacks(it) }
                    val hide = Runnable { museCard.visibility = View.GONE }
                    cardHideTask = hide
                    ui.postDelayed(hide, 60_000L)
                    if (announce) {
                        busy = true
                        speakReply(txt, fromVoice = false)
                    }
                }
                JSONObject().put("displayed", true).put("speechRequested", announce)
            }
            else -> throw IllegalArgumentException()
        }
    }

    // ---- Native Dialogs (all strictly sized <= 754x368dp for Echo Show 5 787x393dp screen) ----

    private fun dismissActiveDialog() {
        activeDialog?.dismiss()
        activeDialog = null
        activeTuneGraph = null
        activeTuneResult = null
    }

    private fun makeDialog(widthDp: Int, heightDp: Int = ViewGroup.LayoutParams.WRAP_CONTENT): Pair<Dialog, LinearLayout> {
        dismissActiveDialog()
        val d = Dialog(a)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            background = NativeUi.rounded(NativeUi.BG_PANEL, 20, a, 0x38FFFFFF, 1)
        }
        d.setContentView(box)
        val maxW = minOf(widthDp, 754)
        val maxH = if (heightDp > 0) minOf(heightDp, 368) else heightDp
        d.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setLayout(dp(maxW), if (maxH > 0) dp(maxH) else maxH)
            @Suppress("DEPRECATION")
            decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
        d.setOnDismissListener {
            if (activeDialog === d) activeDialog = null
            a.immersive()
            updateDimmer()
        }
        activeDialog = d
        updateDimmer()
        return d to box
    }

    private fun twoColPane(build: (LinearLayout, LinearLayout) -> Unit): ScrollView {
        val left = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val right = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        build(left, right)
        val grid = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(14), dp(4), dp(14), dp(10))
            addView(left, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(10) })
            addView(right, LinearLayout.LayoutParams(0, -2, 1f))
        }
        return ScrollView(a).apply {
            isVerticalScrollBarEnabled = false
            addView(grid)
        }
    }

    private fun addGap(parent: LinearLayout, view: View, gapDp: Int = 5) {
        parent.addView(view, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(gapDp) })
    }

    private fun showUnifiedSettingsDialog(initialTab: Int) {
        val (d, box) = makeDialog(754, 368)
        val tabNames = listOf("声・会話", "画面", "連携", "端末")
        val tabButtons = ArrayList<TextView>()
        val panes = ArrayList<View>()

        val head = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(12), dp(6))
            addView(TextView(a).apply {
                text = "設定"
                setTextColor(NativeUi.TEXT_MAIN)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                typeface = NativeUi.uiBoldFont(a)
                setPadding(0, 0, dp(12), 0)
            })
        }
        val tabBar = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        head.addView(tabBar, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(NativeUi.closeButton(a) { d.dismiss() },
            LinearLayout.LayoutParams(dp(34), dp(34)).apply { leftMargin = dp(8) })
        box.addView(head)

        val bodyHost = FrameLayout(a)
        box.addView(bodyHost, LinearLayout.LayoutParams(-1, 0, 1f))

        // Tab 0: Voice & Conversation (balanced 6 rows left / 6 rows right -> fits cleanly with 0 clipping)
        val pane0 = twoColPane { left, right ->
            val tryBtn = NativeUi.iconPillButton(a, "play", "試聴", false, 9).apply {
                setOnClickListener {
                    speech.speak(listOf("もしもし、こはくだよ！"), voiceIndex, { _, _ -> }, { _, _ -> })
                }
            }
            addGap(left, NativeUi.rowContainer(a, "こはくの声",
                NativeUi.spinner(a, listOf("みお", "やまと"), voiceIndex) { voiceIndex = it }, tryBtn))

            addGap(left, NativeUi.sliderRow(a, "音量", a.echo.volume()) { p, seek, lbl ->
                val actual = a.echo.volumePercent(p)
                if (actual >= 0) { seek.progress = actual; lbl.text = "$actual%" }
            })

            val gains = listOf(-6, -3, 0, 3, 6, 9)
            val gainLabels = listOf("-6 dB", "-3 dB", "標準", "+3 dB", "+6 dB", "+9 dB")
            addGap(left, NativeUi.rowContainer(a, "声の大きさ",
                NativeUi.spinner(a, gainLabels, gains.indexOf(a.echo.gainDb()).coerceAtLeast(2)) {
                    a.echo.audioOptions(gains[it], a.echo.isDuckEnabled())
                }))
            addGap(left, NativeUi.rowContainer(a, "返事を読み上げる", NativeUi.toggleButton(a, speakReplies) { speakReplies = it }))
            addGap(left, NativeUi.rowContainer(a, "話す間は音楽を下げる", NativeUi.toggleButton(a, a.echo.isDuckEnabled()) { a.echo.audioOptions(a.echo.gainDb(), it) }))
            addGap(left, NativeUi.rowContainer(a, "合図音", NativeUi.toggleButton(a, cuesEnabled) { cuesEnabled = it }))

            addGap(right, NativeUi.rowContainer(a, "「ねぇ、こはく」で呼ぶ", NativeUi.toggleButton(a, wakeEnabled) { wakeEnabled = it }))
            val sensVals = listOf(1f, 6f, -1f)
            val sensIdx = sensVals.indexOfFirst { abs(it - wakeThreshold) < 0.1f }.let { if (it < 0) 0 else it }
            val tuneBtn = NativeUi.pillButton(a, "テスト", false, 9).apply { setOnClickListener { showWakeTuneDialog() } }
            addGap(right, NativeUi.rowContainer(a, "呼びかけ感度",
                NativeUi.spinner(a, listOf("標準", "慎重", "反応しやすい"), sensIdx) { wakeThreshold = sensVals[it] }, tuneBtn))

            val listenVals = listOf(7, 9, 15, 30)
            addGap(right, NativeUi.rowContainer(a, "聞き取り待ち",
                NativeUi.spinner(a, listOf("7秒", "9秒", "15秒", "30秒"), listenVals.indexOf(listenLimitSec).coerceAtLeast(1)) { listenLimitSec = listenVals[it] }))

            addGap(right, NativeUi.rowContainer(a, "画面の縁を表示", NativeUi.toggleButton(a, edgeEnabled) { edgeEnabled = it }))

            val followSub = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), 0, 0, 0)
                visibility = if (followEnabled) View.VISIBLE else View.GONE
            }
            val limVals = listOf(0, 30, 60)
            addGap(followSub, NativeUi.rowContainer(a, "連続上限",
                NativeUi.spinner(a, listOf("6発話", "30分", "60分"), limVals.indexOf(followMinutes).coerceAtLeast(0)) { followMinutes = limVals[it] }))
            val silVals = listOf(7, 15, 30, 60, 300)
            addGap(followSub, NativeUi.rowContainer(a, "無言終了",
                NativeUi.spinner(a, listOf("7秒", "15秒", "30秒", "1分", "5分"), silVals.indexOf(followSilenceSec).coerceAtLeast(1)) { followSilenceSec = silVals[it] }))

            addGap(right, NativeUi.rowContainer(a, "返事の後も続けて会話", NativeUi.toggleButton(a, followEnabled) {
                followEnabled = it
                followSub.visibility = if (it) View.VISIBLE else View.GONE
            }))
            addGap(right, followSub)

            val asrResult = TextView(a).apply {
                setTextColor(NativeUi.TEXT_ACCENT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = NativeUi.uiFont(a)
                visibility = View.GONE
            }
            val asrBtn = NativeUi.pillButton(a, "認識テスト", false, 9).apply {
                setOnClickListener {
                    asrResult.visibility = View.VISIBLE
                    asrResult.text = "端末内で確認中…"
                    io.execute {
                        val pcm24 = LocalSpeech.speak(a.assets, "今何時？", 0)
                        if (pcm24 == null) { ui.post { asrResult.text = "音声を合成できませんでした" }; return@execute }
                        val len16 = (pcm24.size * 2L / 3L).toInt()
                        val pcm16 = ShortArray(len16 + 8000)
                        for (k in 0 until len16) {
                            val src = k * 1.5
                            val i0 = src.toInt()
                            val f = (src - i0).toFloat()
                            val s0 = pcm24[i0]
                            val s1 = pcm24[minOf(i0 + 1, pcm24.lastIndex)]
                            pcm16[k + 4000] = (s0 * (1f - f) + s1 * f).roundToInt().toShort()
                        }
                        val t0 = SystemClock.elapsedRealtime()
                        val text = LocalSpeech.transcribe(a.assets, pcm16).orEmpty()
                        val sec = (SystemClock.elapsedRealtime() - t0) / 1000.0
                        ui.post {
                            asrResult.text = if (text.isNotEmpty()) String.format(Locale.JAPAN, "「%s」 %.1f秒", text, sec) else "認識できませんでした"
                        }
                    }
                }
            }
            addGap(right, NativeUi.rowContainer(a, "端末内音声認識", asrBtn))
            addGap(right, asrResult)
        }

        // Tab 1: Screen & Room
        val pane1 = twoColPane { left, right ->
            val st = a.echo.status()
            addGap(left, NativeUi.sliderRow(a, "明るさ", st.optInt("brightness")) { p, _, _ ->
                val msg = a.echo.setBrightnessPercent(p)
                showSubtitle(msg, 3500L)
            })
            val luxText = TextView(a).apply {
                val lx = st.optInt("lux", -1)
                text = if (a.echo.isAutoLight()) (if (lx >= 0) "${lx} lx" else "時刻調整") else ""
                setTextColor(NativeUi.TEXT_ACCENT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = NativeUi.numFont(a)
            }
            addGap(left, NativeUi.rowContainer(a, "自動調光", luxText, NativeUi.toggleButton(a, a.echo.isAutoLight()) {
                a.echo.autoLight(it)
            }))
            addGap(left, NativeUi.rowContainer(a, "おやすみモード", NativeUi.toggleButton(a, quietEnabled) { quietEnabled = it }))
            val skies = listOf("auto", "day", "sunset", "night")
            addGap(left, NativeUi.rowContainer(a, "空の色",
                NativeUi.spinner(a, listOf("時刻に合わせる", "青空", "夕暮れ", "星空"), skies.indexOf(skyMode).coerceAtLeast(0)) { skyMode = skies[it] }))

            addGap(right, NativeUi.rowContainer(a, "カメラで動きを追う", NativeUi.toggleButton(a, cameraEnabled) {
                cameraEnabled = it
                prefs.edit().putBoolean("nativeCamera", it).apply()
                if (it) camera.start() else camera.stop()
            }))
            addGap(right, NativeUi.rowContainer(a, "予定を時計下に表示", NativeUi.toggleButton(a, showPlans) { showPlans = it }))
            val rots = listOf("auto", "portrait", "landscape")
            val curRot = prefs.getString("orientation", "auto") ?: "auto"
            addGap(right, NativeUi.rowContainer(a, "画面の向き",
                NativeUi.spinner(a, listOf("端末に合わせる", "縦向き", "横向き"), rots.indexOf(curRot).coerceAtLeast(0)) {
                    prefs.edit().putString("orientation", rots[it]).apply()
                    a.applyRotation(rots[it])
                }))
        }

        // Tab 2: Integrations (no weather)
        val pane2 = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(14))
            val ms = museState ?: muse.currentState()
            val mStatus = if (ms.connected) "接続中" else if (ms.paired) "接続確認中" else "未接続"
            addView(NativeUi.pillButton(a, "Muse 連携設定　（$mStatus）", primary = true, radiusDp = 14).apply {
                minHeight = dp(46)
                setOnClickListener { showMuseDialog() }
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
            addView(NativeUi.pillButton(a, "AI・SwitchBot 設定", primary = false, radiusDp = 14).apply {
                minHeight = dp(46)
                setOnClickListener { showOnlineSettingsDialog() }
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
            addView(NativeUi.pillButton(a, "スマホから設定（QR）", primary = false, radiusDp = 14).apply {
                minHeight = dp(46)
                setOnClickListener { showPhoneQrDialog() }
            }, LinearLayout.LayoutParams(-1, -2))
        }

        // Tab 3: Device & System
        val pane3 = twoColPane { left, right ->
            val boot = prefs.getBoolean("wakeBoot", true)
            val bg = prefs.getBoolean("wakeBackground", false)
            addGap(left, NativeUi.rowContainer(a, "電源オンで自動起動", NativeUi.toggleButton(a, boot) {
                prefs.edit().putBoolean("wakeBoot", it).apply()
            }))
            addGap(left, NativeUi.rowContainer(a, "ほかのアプリでも待受", NativeUi.toggleButton(a, bg) {
                prefs.edit().putBoolean("wakeBackground", it).apply()
                WakeService.sync(a)
            }))
            if (!WakeService.canOpen(a)) {
                addGap(left, NativeUi.pillButton(a, "自動で画面を開く許可", false, 11).apply {
                    setOnClickListener {
                        runCatching { a.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${a.packageName}"))) }
                    }
                })
            }
            addGap(left, TextView(a).apply {
                text = "カメラ・マイク停止"
                setTextColor(0xFFFFDBE6.toInt())
                typeface = NativeUi.uiBoldFont(a)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                gravity = Gravity.CENTER
                background = NativeUi.rounded(NativeUi.BG_DANGER, 11, a)
                setPadding(dp(12), dp(9), dp(12), dp(9))
                setOnClickListener {
                    cameraEnabled = false
                    prefs.edit().putBoolean("nativeCamera", false).apply()
                    camera.stop()
                    wakeEnabled = false
                    d.dismiss()
                    showSubtitle("カメラとマイクを停止しました", 3500L)
                }
            })

            val st = a.echo.status()
            val up = st.optLong("uptime")
            val healthText = buildString {
                append(if (hardwareMuted) "マイク消音中" else if (wakeEnabled) "呼びかけオン" else "呼びかけオフ")
                append(if (st.optBoolean("network")) "　ネット接続あり\n" else "　オフライン\n")
                append("空き ${st.optLong("free")} / ${st.optLong("total")} MB　起動 ${up / 3600}時間${(up / 60) % 60}分\n")
                append("こはく Link Native　${st.optString("version")}\n")
                append("Live2D: ${if (Live2DNative.isAvailable()) "Native GL" else "N/A"} / Speech: ${if (LocalSpeech.isAvailable()) "NEON JNI" else "N/A"}")
            }
            addGap(right, TextView(a).apply {
                text = healthText
                setTextColor(NativeUi.TEXT_SUB)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = NativeUi.uiFont(a)
                setLineSpacing(dp(4).toFloat(), 1f)
                background = NativeUi.rounded(NativeUi.BG_ROW, 11, a)
                setPadding(dp(12), dp(10), dp(12), dp(10))
            })
        }

        panes.addAll(listOf(pane0, pane1, pane2, pane3))
        for (p in panes) bodyHost.addView(p, FrameLayout.LayoutParams(-1, -1))

        fun selectTab(idx: Int) {
            for (i in panes.indices) {
                panes[i].visibility = if (i == idx) View.VISIBLE else View.GONE
                val b = tabButtons[i]
                b.background = if (i == idx) NativeUi.primaryGradient(10, a) else NativeUi.rounded(0x18FFFFFF, 10, a)
                b.setTextColor(if (i == idx) NativeUi.TEXT_DARK else NativeUi.TEXT_SUB)
            }
        }
        tabNames.forEachIndexed { idx, name ->
            val btn = TextView(a).apply {
                text = name
                typeface = NativeUi.uiBoldFont(a)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                gravity = Gravity.CENTER
                minHeight = dp(32)
                setOnClickListener { selectTab(idx) }
            }
            tabButtons.add(btn)
            tabBar.addView(btn, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6) })
        }
        selectTab(initialTab.coerceIn(0, 3))
        d.show()
    }

    private fun showMuseDialog() {
        val ms = muse.currentState()
        val (d, box) = makeDialog(if (ms.paired) 754 else 500, 368)

        val head = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(12), dp(6))
            addView(TextView(a).apply {
                text = "Muse"
                setTextColor(NativeUi.TEXT_MAIN)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                typeface = NativeUi.numFont(a)
                setPadding(0, 0, dp(10), 0)
            })
            addView(TextView(a).apply {
                text = ms.status.ifEmpty { if (ms.paired) "接続確認中" else if (ms.token) "登録準備完了" else "未接続" }
                setTextColor(NativeUi.TEXT_ACCENT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = NativeUi.uiFont(a)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(NativeUi.closeButton(a) { d.dismiss() })
        }
        box.addView(head)

        if (!ms.paired) {
            val content = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(8), dp(18), dp(14))
            }
            if (ms.pairing) {
                addGap(content, TextView(a).apply {
                    text = ms.bleName
                    setTextColor(NativeUi.TEXT_ACCENT)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                    typeface = NativeUi.numFont(a)
                }, 10)
                addGap(content, NativeUi.pillButton(a, "受付を終了", false).apply {
                    setOnClickListener { muse.cancelPairing(); d.dismiss(); showMuseDialog() }
                })
            } else {
                if (!ms.token) {
                    addGap(content, NativeUi.pillButton(a, "スマホでトークンを登録（QR）", false).apply {
                        setOnClickListener { showPhoneQrDialog() }
                    }, 8)
                }
                val tokenInput = NativeUi.editField(a, "mgst_…（本体で直接入力）", password = true)
                if (!ms.token) addGap(content, tokenInput, 8)
                val errView = TextView(a).apply {
                    setTextColor(0xFFFFDBAD.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f); typeface = NativeUi.uiFont(a)
                }
                addGap(content, NativeUi.pillButton(a, "ペアリング開始", true).apply {
                    setOnClickListener {
                        val err = muse.startPairing(tokenInput.text.toString())
                        if (err != null) errView.text = err
                        else { d.dismiss(); showMuseDialog() }
                    }
                }, 6)
                addGap(content, errView)
            }
            box.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
            d.show()
            return
        }

        // Paired: 2-column layout fits ALL 10 controls on ONE screen with zero scrolling and zero clipping
        val body = twoColPane { left, right ->
            val actions = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
            actions.addView(NativeUi.iconPillButton(a, "call", "通話する", true, 11).apply {
                isEnabled = ms.connected
                alpha = if (ms.connected) 1f else 0.45f
                setOnClickListener { d.dismiss(); setMenuOpen(false); startMuseCall() }
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
            actions.addView(NativeUi.iconPillButton(a, "camera", "写真で質問", false, 11).apply {
                isEnabled = ms.connected
                alpha = if (ms.connected) 1f else 0.45f
                setOnClickListener { d.dismiss(); setMenuOpen(false); openPhotoDialog() }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addGap(left, actions, 7)

            addGap(left, NativeUi.rowContainer(a, "会話 ${ms.session}", NativeUi.pillButton(a, "新しい会話", false, 9).apply {
                setOnClickListener { muse.newThread(); d.dismiss(); showMuseDialog() }
            }), 6)
            val providers = listOf("muse", "openai", "local")
            addGap(left, NativeUi.rowContainer(a, "普段の依頼",
                NativeUi.spinner(a, listOf("Muse", "端末＋OpenAI", "端末のみ"), providers.indexOf(ms.provider).coerceAtLeast(0)) {
                    muse.updateOptions(provider = providers[it])
                }), 6)
            addGap(left, NativeUi.rowContainer(a, "音声認識",
                NativeUi.spinner(a, listOf("Muse 音声送信", "端末内文字化"), if (ms.voice) 0 else 1) {
                    muse.updateOptions(voice = it == 0)
                }), 6)
            val mins = listOf(5, 15, 30, 60)
            addGap(left, NativeUi.rowContainer(a, "通話時間の上限",
                NativeUi.spinner(a, listOf("5分", "15分", "30分", "60分"), mins.indexOf(ms.callMinutes).coerceAtLeast(0)) {
                    muse.updateOptions(callMinutes = mins[it])
                }), 6)

            addGap(right, NativeUi.rowContainer(a, "呼びかけで即リアルタイム通話",
                NativeUi.toggleButton(a, ms.directCall) { muse.updateOptions(directCall = it) }), 6)
            addGap(right, NativeUi.rowContainer(a, "会話中に予定の照会を許可",
                NativeUi.toggleButton(a, ms.agenda) { muse.updateOptions(agenda = it) }), 6)
            addGap(right, NativeUi.rowContainer(a, "待受中も Muse から端末を操作",
                NativeUi.toggleButton(a, ms.remote) { muse.updateOptions(remote = it) }), 6)
            addGap(right, NativeUi.rowContainer(a, "Muse の通知を表示・読み上げ",
                NativeUi.toggleButton(a, ms.notify) { muse.updateOptions(notify = it) }), 7)

            val foot = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
            foot.addView(NativeUi.pillButton(a, "再接続", false, 11).apply {
                setOnClickListener { muse.reconnect(); d.dismiss() }
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
            var armedUnpair = 0L
            foot.addView(TextView(a).apply {
                text = "連携を解除"
                setTextColor(0xFFFFDBE6.toInt())
                typeface = NativeUi.uiBoldFont(a)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                gravity = Gravity.CENTER
                minHeight = dp(32)
                background = NativeUi.rounded(NativeUi.BG_DANGER, 11, a)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                setOnClickListener {
                    val now = SystemClock.elapsedRealtime()
                    if (now > armedUnpair) {
                        armedUnpair = now + 7000L
                        text = "もう一度押して解除"
                    } else {
                        muse.unpair(); d.dismiss()
                    }
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addGap(right, foot, 4)
        }
        box.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        d.show()
    }

    private fun showTimersDialog() {
        val (d, box) = makeDialog(540, 360)
        box.addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(12), dp(6))
            addView(TextView(a).apply {
                text = "タイマー・予定"; setTextColor(NativeUi.TEXT_MAIN); setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); typeface = NativeUi.uiBoldFont(a)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(NativeUi.closeButton(a) { d.dismiss() })
        })
        val body = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(4), dp(16), dp(12)) }
        val presets = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        val listBox = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }

        fun refreshList() {
            listBox.removeAllViews()
            if (store.alerts.isEmpty()) {
                listBox.addView(TextView(a).apply {
                    text = "まだありません"; setTextColor(NativeUi.TEXT_SUB); typeface = NativeUi.uiFont(a); setPadding(dp(4), dp(8), 0, 0)
                })
                return
            }
            store.alerts.forEachIndexed { idx, item ->
                val txt = if (item.kind == "timer") "タイマー　残り ${KohakuStore.durationText(item.at - System.currentTimeMillis())}"
                else "${KohakuStore.whenText(item.at)}　${item.label}"
                listBox.addView(NativeUi.rowContainer(a, txt, NativeUi.pillButton(a, "削除", false, 9).apply {
                    setOnClickListener { store.removeAlert(idx); refreshList(); tickClockAndState() }
                }), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
            }
        }
        for ((label, sec) in listOf("1分" to 60, "3分" to 180, "5分" to 300, "10分" to 600)) {
            presets.addView(NativeUi.pillButton(a, label, false, 11).apply {
                setOnClickListener {
                    val msg = store.addAlert("timer", "タイマー", System.currentTimeMillis() + sec * 1000L)
                    refreshList(); tickClockAndState(); showSubtitle(msg, 3500L)
                }
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6) })
        }
        body.addView(presets)
        val input = NativeUi.editField(a, "1時間後の予定を追加")
        val addRow = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(input, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
            addView(NativeUi.pillButton(a, "追加", true).apply {
                setOnClickListener {
                    val label = input.text.toString().trim()
                    if (label.isNotEmpty()) {
                        store.addAlert("reminder", label, System.currentTimeMillis() + 3_600_000L)
                        input.setText(""); refreshList(); tickClockAndState()
                    }
                }
            })
        }
        body.addView(addRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        body.addView(ScrollView(a).apply { addView(listBox) }, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(6) })
        box.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        refreshList()
        d.show()
    }

    private fun showOnlineSettingsDialog() {
        val (d, box) = makeDialog(740, 360)
        box.addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(12), dp(6))
            addView(TextView(a).apply {
                text = "AI・SwitchBot"; setTextColor(NativeUi.TEXT_MAIN); setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); typeface = NativeUi.uiBoldFont(a)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(NativeUi.closeButton(a) { d.dismiss() })
        })
        val host = FrameLayout(a)
        val statusText = TextView(a).apply {
            setTextColor(NativeUi.TEXT_ACCENT); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f); typeface = NativeUi.uiFont(a)
            setPadding(dp(16), dp(6), dp(16), dp(6))
        }
        box.addView(host, LinearLayout.LayoutParams(-1, 0, 1f))
        d.show()

        io.execute {
            val cfg = runCatching { a.echo.online.status() }.getOrElse { JSONObject() }
            ui.post {
                if (activeDialog !== d) return@post
                var aiOn = cfg.optBoolean("aiEnabled")
                val aiKeyField = NativeUi.editField(a, if (cfg.optBoolean("hasAi")) "登録済み" else "OpenAI API キー", password = true)
                var swOn = cfg.optBoolean("switchEnabled")
                val swTokField = NativeUi.editField(a, if (cfg.optBoolean("hasSwitch")) "登録済み" else "SwitchBot トークン", password = true)
                val swSecField = NativeUi.editField(a, if (cfg.optBoolean("hasSwitch")) "登録済み" else "SwitchBot シークレット", password = true)
                val lightField = NativeUi.editField(a, "照明デバイスID", cfg.optString("lightId"))
                val acField = NativeUi.editField(a, "エアコンデバイスID", cfg.optString("acId"))

                val pane = twoColPane { left, right ->
                    addGap(left, NativeUi.rowContainer(a, "単体 OpenAI 会話", NativeUi.toggleButton(a, aiOn) { aiOn = it }), 7)
                    addGap(left, aiKeyField, 10)
                    addGap(left, NativeUi.pillButton(a, "保存して更新", primary = true, radiusDp = 12).apply {
                        minHeight = dp(40)
                        setOnClickListener {
                            statusText.text = "保存中…"
                            val patch = JSONObject()
                                .put("weatherEnabled", false)
                                .put("aiEnabled", aiOn).put("switchEnabled", swOn)
                                .put("lightId", lightField.text.toString().trim()).put("acId", acField.text.toString().trim())
                            if (aiKeyField.text.isNotBlank()) patch.put("aiKey", aiKeyField.text.toString().trim())
                            if (swTokField.text.isNotBlank()) patch.put("switchToken", swTokField.text.toString().trim())
                            if (swSecField.text.isNotBlank()) patch.put("switchSecret", swSecField.text.toString().trim())
                            io.execute {
                                val err = runCatching { a.echo.online.configure(patch) }.exceptionOrNull()?.message
                                ui.post { statusText.text = err ?: "保存しました" }
                            }
                        }
                    }, 6)
                    addGap(left, statusText)

                    addGap(right, NativeUi.rowContainer(a, "SwitchBot 操作", NativeUi.toggleButton(a, swOn) { swOn = it }), 6)
                    addGap(right, swTokField, 6)
                    addGap(right, swSecField, 6)
                    addGap(right, lightField, 6)
                    addGap(right, acField, 4)
                }
                host.addView(pane, FrameLayout.LayoutParams(-1, -1))
            }
        }
    }

    private var phoneQrImage: ImageView? = null
    private var phoneQrHint: TextView? = null

    private fun showPhoneQrDialog() {
        val (d, box) = makeDialog(440, 360)
        box.addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(12), dp(4))
            addView(TextView(a).apply {
                text = "スマホ設定"; setTextColor(NativeUi.TEXT_MAIN); setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); typeface = NativeUi.uiBoldFont(a)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(NativeUi.closeButton(a) { a.echo.phone.cancel(); d.dismiss() })
        })
        val img = ImageView(a).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        val hint = TextView(a).apply {
            text = "Wi-Fi 設定ページを準備中…"
            setTextColor(NativeUi.TEXT_SUB); gravity = Gravity.CENTER; setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = NativeUi.uiFont(a)
            setPadding(dp(16), dp(6), dp(16), dp(10))
        }
        phoneQrImage = img; phoneQrHint = hint
        box.addView(img, LinearLayout.LayoutParams(dp(210), dp(210)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(6) })
        box.addView(hint)
        d.setOnDismissListener {
            if (activeDialog === d) activeDialog = null
            phoneQrImage = null; phoneQrHint = null
            a.echo.phone.cancel()
            updateDimmer()
        }
        d.show()
        a.echo.phone.open()
    }

    private fun updatePhoneQr(url: String) {
        val bmp = QrRenderer.render(url, dp(210))
        phoneQrImage?.setImageBitmap(bmp)
        phoneQrHint?.text = "同じ Wi-Fi のスマホで読み取ってください（5分間有効）"
    }

    private fun showPhoneConfirm(summary: String) {
        val (d, box) = makeDialog(440)
        box.setPadding(dp(18), dp(16), dp(18), dp(16))
        box.addView(TextView(a).apply {
            text = "設定の確認"; setTextColor(NativeUi.TEXT_MAIN); setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); typeface = NativeUi.uiBoldFont(a)
        })
        box.addView(TextView(a).apply {
            text = summary; setTextColor(NativeUi.TEXT_SUB); setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f); typeface = NativeUi.uiFont(a)
            setPadding(0, dp(10), 0, dp(14))
        })
        val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(NativeUi.pillButton(a, "やめる", false).apply {
            setOnClickListener { a.echo.phone.cancel(); d.dismiss() }
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(10) })
        row.addView(NativeUi.pillButton(a, "保存する", true).apply {
            setOnClickListener { a.echo.phone.approve() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        box.addView(row)
        d.show()
    }

    private fun showWakeTuneDialog() {
        val (d, box) = makeDialog(500, 355)
        val graph = NativeUi.TuneGraphView(a).apply { threshold = wakeThreshold }
        val result = TextView(a).apply {
            text = "3秒テストを押して「ねぇ、こはく」と呼んでね"
            setTextColor(NativeUi.TEXT_ACCENT); gravity = Gravity.CENTER; setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = NativeUi.uiFont(a)
        }
        val valView = TextView(a).apply {
            text = String.format(Locale.US, "%.2f", wakeThreshold)
            setTextColor(NativeUi.TEXT_MAIN); setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f); typeface = NativeUi.numFont(a)
        }
        val seek = SeekBar(a).apply {
            max = 48
            progress = ((wakeThreshold + 3f) * 4f).roundToInt().coerceIn(0, 48)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = p / 4f - 3f
                    graph.threshold = v
                    graph.invalidate()
                    valView.text = String.format(Locale.US, "%.2f", v)
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        activeTuneGraph = graph; activeTuneResult = result
        box.setPadding(dp(16), dp(10), dp(16), dp(12))
        box.addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(TextView(a).apply { text = "「ねぇ、こはく」感度テスト"; setTextColor(NativeUi.TEXT_MAIN); setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f); typeface = NativeUi.uiBoldFont(a) }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(NativeUi.closeButton(a) { d.dismiss() })
        })
        box.addView(graph, LinearLayout.LayoutParams(-1, dp(96)).apply { topMargin = dp(8) })
        box.addView(result, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        box.addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(TextView(a).apply { text = "検知ライン"; setTextColor(NativeUi.TEXT_SUB); typeface = NativeUi.uiFont(a) }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(valView)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        box.addView(seek)
        val actions = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(NativeUi.pillButton(a, "標準", false).apply {
            setOnClickListener { seek.progress = 16 }
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6) })
        actions.addView(NativeUi.pillButton(a, "3秒テスト", true).apply {
            setOnClickListener {
                graph.clear(); result.text = "呼びかけてね　あと3秒"
                voiceLoop.startTune()
            }
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6) })
        actions.addView(NativeUi.pillButton(a, "保存", false).apply {
            setOnClickListener { wakeThreshold = seek.progress / 4f - 3f; d.dismiss() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        box.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        d.setOnDismissListener {
            if (activeDialog === d) activeDialog = null
            activeTuneGraph = null; activeTuneResult = null
            if (wakeEnabled && !hardwareMuted) voiceLoop.startWake() else voiceLoop.stop()
            updateDimmer()
        }
        d.show()
    }

    private fun openPhotoDialog() {
        val ms = museState ?: muse.currentState()
        if (!ms.connected) { showSubtitle("Muse に接続していません", 3500L); return }
        if (!camera.running && !camera.start()) { showSubtitle("カメラをオンにしてください", 3500L); return }
        val (d, box) = makeDialog(500, 360)
        box.setPadding(dp(16), dp(10), dp(16), dp(12))
        val preview = ImageView(a).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(0xFF141328.toInt()) }
        val qField = NativeUi.editField(a, "これは何かな？")
        var capturedBytes: ByteArray? = null
        val sendBtn = NativeUi.pillButton(a, "この写真を送信", true).apply { isEnabled = false }

        fun takeShot() {
            sendBtn.isEnabled = false
            camera.captureJpeg { bytes ->
                ui.post {
                    if (activeDialog !== d) return@post
                    capturedBytes = bytes
                    if (bytes != null) {
                        preview.setImageBitmap(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                        sendBtn.isEnabled = true
                    }
                }
            }
        }
        box.addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(TextView(a).apply { text = "写真で質問"; setTextColor(NativeUi.TEXT_MAIN); setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f); typeface = NativeUi.uiBoldFont(a) }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(NativeUi.closeButton(a) { d.dismiss() })
        })
        box.addView(preview, LinearLayout.LayoutParams(-1, dp(168)).apply { topMargin = dp(6) })
        box.addView(qField, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        val btns = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        btns.addView(NativeUi.pillButton(a, "撮り直す", false).apply { setOnClickListener { takeShot() } }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
        sendBtn.setOnClickListener {
            val bytes = capturedBytes ?: return@setOnClickListener
            val q = qField.text.toString().trim().ifEmpty { "これは何かな？" }
            d.dismiss()
            handleTextTurn(q, fromVoice = false, imageBase64 = Base64.encodeToString(bytes, Base64.NO_WRAP))
        }
        btns.addView(sendBtn, LinearLayout.LayoutParams(0, -2, 1f))
        box.addView(btns, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        d.show()
        takeShot()
    }

    private fun showAlarmRingDialog(item: KohakuStore.AlertItem) {
        if (inCall) endMuseCall(null)
        cancelTurn(silent = true)
        speech.playCue("alarm")
        live2d.playPose("smile", "cheer")
        val d = AlertDialog.Builder(a)
            .setTitle(item.label)
            .setMessage("${KohakuStore.whenText(item.at)} になりました。")
            .setPositiveButton("止める") { _, _ -> store.dismissFirstAlert(false); ringingAlert = null; tickClockAndState() }
            .setNegativeButton("5分後に再通知") { _, _ -> store.dismissFirstAlert(true); ringingAlert = null; tickClockAndState() }
            .setOnCancelListener { store.dismissFirstAlert(false); ringingAlert = null; tickClockAndState() }
            .create()
        ringingAlert = d
        d.show()
    }
}
