package jp.kohaku.roomlink

import android.Manifest
import jp.nuits.muse.protocol.CommandFailure
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.Base64
import android.util.TypedValue
import android.view.*
import android.view.animation.DecelerateInterpolator
import android.widget.*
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
 *  - Outfit + Android sans-serif typography, custom Canvas vector icons (zero emojis)
 *  - Synchronized chunked live captions (no history dialog clutter)
 *  - Every dialog strictly sized within 754x368dp so nothing clips
 */
internal class NativeApp(private val a: Main) : NativeHost {
    private val ui = Handler(Looper.getMainLooper())
    private val io = Executors.newFixedThreadPool(3)
    private val prefs by lazy { a.getPreferences(Context.MODE_PRIVATE) }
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
    private val greeting by lazy { StandbyGreeting(prefs.getLong("lastGreetingMs", 0L)) }
    private val camera by lazy {
        CameraTracker(a) { x, y, nearby ->
            live2d.setLookTarget(x, y)
            if (nearby) ui.post { onNearbyMotion() }
        }
    }

    // Core views
    private lateinit var root: FrameLayout
    private lateinit var live2d: Live2DView
    private val home by lazy { HomeController(a, muse, music, io) }
    private lateinit var standbyCol: HomeBoard
    private var clockMinute = Long.MIN_VALUE
    private var clockZone = ""
    private lateinit var stopReplyBtn: FrameLayout
    private lateinit var moreBtn: FrameLayout
    private lateinit var subtitleView: TextView
    private lateinit var captions: LiveCaptions
    private lateinit var museCard: LinearLayout
    private lateinit var museCardTitle: TextView
    private lateinit var museCardBody: TextView
    private val music by lazy { PlaybackControls(a) }
    private var videoPanel: VideoPanel? = null
    private lateinit var callTitle: TextView
    private var chatLabel = ""
    private var videoDefault: Boolean
        get() = prefs.getBoolean("videoDefault", false)
        set(value) { prefs.edit().putBoolean("videoDefault", value).apply() }
    private lateinit var callBar: LinearLayout
    private lateinit var callPhaseView: TextView
    private lateinit var menuOverlay: FrameLayout
    private lateinit var menuCallBtn: LinearLayout
    private lateinit var menuPhotoBtn: LinearLayout
    private lateinit var menuMicBtn: LinearLayout
    private lateinit var dockMuseDot: View
    private lateinit var dimmerView: FrameLayout
    private lateinit var nightClock: TextView
    private lateinit var signalFrame: NativeUi.SignalFrameView

    // Active state
    private var museState: MuseLink.State? = null
    private var activeDialog: PanelDialog? = null
        set(value) {
            field = value
            // A menu revealed after phone setup gets a full interval of its own.
            resetPanelIdle()
        }
    private var museDialog: Dialog? = null
    private var museDialogMode: String = ""
    private var museDialogStatus: TextView? = null
    private var museDialogBleName: TextView? = null
    private var museDialogPhotoBtn: View? = null
    private var menuOpen = false
    private var lastPanelInput = 0L
    private var panelTouchDown = false
    private var busy = false
    private var listening = false
    private var inCall = false
    private var pendingThread: String? = null
    private var endNotice = false
    private var waitingForMuse = false
    private var retriedConnection = false
    private var callReady = false
    private val callStartTimeout = Runnable {
        if (inCall && !callReady) {
            val message = if (waitingForMuse && muse.currentState().unreachable)
                "Muse サーバーに接続できません。接続後にもう一度呼んでください"
            else "Muse への接続がタイムアウトしました"
            endMuseCall(message)
        }
    }
    private var callSpeaking = false
    private var callEpoch = 0
    private var turnEpoch = 0
    private val backgroundWake = Runnable {
        if (wakeEnabled && !menuOpen) onWakeTriggered()
    }
    private var nearbyUntil = 0L
    private var lastDriftBucket = -1L
    private var dimmerDark = false
    private var captionHideTask: Runnable? = null
    private var cardHideTask: Runnable? = null
    private var pendingAiPose: KohakuSkills.AvatarCommand? = null
    private var pendingAiPoseTask: Runnable? = null
    private var openingConversation = false
    private var followTurnsLeft = 0
    private var sessionDeadline = 0L
    private var cameraEnabled = true
    private var greetingEnabled: Boolean
        get() = prefs.getBoolean("nativeGreeting", false)
        set(value) {
            greeting.reset(SystemClock.elapsedRealtime())
            prefs.edit().putBoolean("nativeGreeting", value).apply()
        }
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
    private val voiceNames = listOf("みお", "やまと", "みみ", "シトラ", "メイド K2")
    private var voiceIndex: Int
        get() = prefs.getInt("nativeVoice", 0).coerceIn(0, voiceNames.lastIndex)
        set(v) { prefs.edit().putInt("nativeVoice", v.coerceIn(0, voiceNames.lastIndex)).apply() }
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
    private var burnInEnabled: Boolean
        get() = prefs.getBoolean("nativeBurnIn", true)
        set(v) {
            prefs.edit().putBoolean("nativeBurnIn", v).apply()
            live2d.burnInProtection = v
            if (!v) resetBurnInDrift() else { lastDriftBucket = -1L; tickClockAndState() }
        }
    private var aiAvatarEnabled: Boolean
        get() = prefs.getBoolean("nativeAiAvatar", true)
        set(v) {
            prefs.edit().putBoolean("nativeAiAvatar", v).apply()
            if (!v) { clearPendingAiPose(); live2d.stopPose() }
        }
    private var skyMode: String
        get() = prefs.getString("nativeSky", "auto") ?: "auto"
        set(v) { prefs.edit().putString("nativeSky", v).apply(); clockMinute = Long.MIN_VALUE; tickClockAndState() }
    private var wakeEnabled: Boolean
        get() = prefs.getBoolean("wakeEnabled", true)
        set(v) {
            prefs.edit().putBoolean("wakeEnabled", v).apply()
            voiceLoop.wakeEnabled = v
            WakeService.sync(a)
            if (v && !busy && !listening && !inCall && !hardwareMuted && a.foreground) voiceLoop.startWake() else if (!v) voiceLoop.stop()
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
        live2d.burnInProtection = burnInEnabled
        a.setContentView(root)
        wireCallbacks()
        AdminReceiver.host = java.lang.ref.WeakReference(this)
        WakeService.watch(a, muteReceiver)
        speech.warmAsync()
        requestInitialPermissions()
        tickClockAndState()
        ui.postDelayed(ticker, 1000L)
    }

    override fun onResume() {
        resetPanelIdle()
        greeting.reset(SystemClock.elapsedRealtime())
        live2d.onResume()
        live2d.burnInProtection = burnInEnabled
        syncMuteState()
        muse.resume()
        voiceLoop.threshold = wakeThreshold.toDouble()
        voiceLoop.wakeEnabled = wakeEnabled
        voiceLoop.listenTimeoutSec = listenLimitSec
        ui.removeCallbacks(backgroundWake)
        if (WakeService.takeWake() && wakeEnabled && !hardwareMuted) ui.postDelayed(backgroundWake, 250L)
        if (wakeEnabled && !hardwareMuted && !inCall && !busy) {
            voiceLoop.startWake()
        }
        if (cameraEnabled) {
            ui.postDelayed({ if (a.foreground && cameraEnabled) camera.start() }, 900L)
        }
        updateDimmer()
    }

    override fun onPause() {
        openingConversation = false
        ui.removeCallbacks(backgroundWake)
        live2d.onPause()
        cancelTurn(silent = true)
        if (inCall) endMuseCall(null)
        voiceLoop.stop()
        camera.stop()
        muse.pause()
        dismissActiveDialog()
    }

    override fun onDestroy() {
        home.cancelRefresh()
        if (AdminReceiver.host.get() === this) AdminReceiver.host.clear()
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
        if (a.foreground && a.has(Manifest.permission.RECORD_AUDIO)) muse.prepareCall()
        if (a.has(Manifest.permission.RECORD_AUDIO) && wakeEnabled && !hardwareMuted && !inCall && !busy) {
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

        // 1. Keep all home content and the menu together, clear of the avatar.
        val actionRow = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        moreBtn = FrameLayout(a).apply {
            background = NativeUi.rounded(0xAA1B1B3E.toInt(), 21, a, 0x38FFFFFF, 1)
            minimumWidth = dp(42); minimumHeight = dp(40)
            isClickable = true; isFocusable = true
            addView(NativeUi.IconView(a, "more", NativeUi.TEXT_MAIN),
                FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            setOnClickListener { setMenuOpen(true) }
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
        actionRow.addView(moreBtn, LinearLayout.LayoutParams(dp(42), dp(40)))
        actionRow.addView(stopReplyBtn, LinearLayout.LayoutParams(dp(40), dp(40)).apply { leftMargin = dp(8) })

        standbyCol = home.build(actionRow, ::openWidget)
        root.addView(standbyCol, FrameLayout.LayoutParams(dp(HomeBoard.WIDTH_DP), -1, Gravity.START))

        // 2. Transient device messages, separate from the two conversation speakers.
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

        // 3. Muse display.card / notification card (top right, supports pinned multi-line cards)
        museCardTitle = TextView(a).apply {
            text = "Muse"
            setTextColor(NativeUi.TEXT_ACCENT)
            typeface = NativeUi.uiBoldFont(a)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            isSingleLine = true
        }
        museCardBody = TextView(a).apply {
            setTextColor(NativeUi.TEXT_MAIN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = NativeUi.uiFont(a)
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(14), dp(6), dp(14), dp(12))
        }
        val cardScroll = ScrollView(a).apply {
            isVerticalScrollBarEnabled = false
            addView(museCardBody)
        }
        museCard = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            background = NativeUi.rounded(0xF023223F.toInt(), 18, a, 0x40FFFFFF, 1)
            visibility = View.GONE
            addView(LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(6), dp(8), dp(4))
                addView(museCardTitle, LinearLayout.LayoutParams(0, -2, 1f))
                addView(NativeUi.closeButton(a) { hideMuseCard() })
            })
            addView(cardScroll, LinearLayout.LayoutParams(-1, -2))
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
                    callTitle = this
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

        captions = LiveCaptions(a, ::updateDimmer)
        root.addView(captions)
        captions.position(callBar, false)
        callBar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (inCall) captions.position(callBar, true)
        }

        // 5. Streamlined Menu Overlay (zero emojis, no caption history button, fits cleanly in 393dp height)
        menuOverlay = PanelFrame().apply {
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
        menuCallBtn = shortcutBtn("call", "音声通話") { setMenuOpen(false); startMuseCall(false) }
        menuPhotoBtn = shortcutBtn("camera", "写真で質問") { setMenuOpen(false); openPhotoDialog() }
        shortcuts.addView(menuCallBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
        shortcuts.addView(shortcutBtn("video", "ビデオ") {
            setMenuOpen(false)
            startMuseCall(true)
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
        shortcuts.addView(menuPhotoBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
        shortcuts.addView(shortcutBtn("play", "音楽") { showMusic() }, LinearLayout.LayoutParams(0, -2, 1f))

        menuMicBtn = NativeUi.iconPillButton(a, "wave", "話しかける", primary = true, radiusDp = 20).apply {
            minimumHeight = dp(40)
            setOnClickListener { setMenuOpen(false); onVoiceButtonTap() }
        }

        menuPanel.addView(menuHeader)
        menuPanel.addView(shortcuts, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        menuPanel.addView(menuMicBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(9) })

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

        // The black clock is ordinary content. Only Android controls display brightness.
        nightClock = TextView(a).apply {
            typeface = NativeUi.clockFont(a)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 68f)
            setTextColor(0xFF876C62.toInt())
            includeFontPadding = false
        }
        dimmerView = FrameLayout(a).apply {
            setBackgroundColor(Color.BLACK)
            alpha = 0f
            visibility = View.GONE
            addView(nightClock, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            contentDescription = "おやすみモードを一時解除"
            setOnClickListener { wakeDisplayTemporarily() }
        }
        root.addView(dimmerView, FrameLayout.LayoutParams(-1, -1))

        // 7. 4-edge voice state frame
        signalFrame = NativeUi.SignalFrameView(a)
        root.addView(signalFrame, FrameLayout.LayoutParams(-1, -1))
    }

    private fun wireCallbacks() {
        a.echo.phone.setCallbacks(object : PhoneSetup.Listener {
            override fun onQrReady(url: String) { updatePhoneQr(url) }
            override fun onProposal(summary: String, isMuseToken: Boolean) { showPhoneConfirm(summary) }
            override fun onSaved(isMuseToken: Boolean) {
                activeDialog?.setOnDismissListener(null)
                phoneQrDialog = null
                dismissActiveDialog()
                showSubtitle(if (isMuseToken) "Muse トークンを保存しました" else "設定を保存しました", 5000L)
                if (isMuseToken) showMuseDialog()
            }
            override fun onError(message: String) {
                activeDialog?.setOnDismissListener(null)
                phoneQrDialog = null
                dismissActiveDialog()
                showSubtitle(message, 6000L)
            }
            override fun onClosed() {}
        }, object : PhoneSetup.TokenSink {
            override fun validToken(value: String) = muse.validToken(value)
            override fun saveToken(value: String) = muse.saveToken(value)
        }, object : PhoneSetup.ConfigBridge {
            override fun snapshot(): JSONObject = buildPhoneSnapshot()
            override fun validateAndSummarize(proposed: JSONObject): String = validatePhonePatch(proposed)
            override fun apply(approved: JSONObject) { applyPhonePatch(approved) }
        })

        muse.listener = object : MuseLink.Listener {
            override fun onStateChanged(state: MuseLink.State) {
                val prev = museState
                museState = state
                if (!state.paired) {
                    home.onUnpaired()
                    if (prev?.paired == true) hideMuseCard()
                }
                val confirm = muse.needsConfirmation()
                if (confirm && !endNotice && a.foreground)
                    showSubtitle("Muse で終話を確認し、設定の「端末」で待受を再開してください", 9000L)
                endNotice = confirm && a.foreground
                if (!inCall && !busy && !listening && a.foreground && wakeEnabled && !hardwareMuted) {
                    if (muse.endingCall()) {
                        if (voiceLoop.mode == VoiceLoop.Mode.WAKE) voiceLoop.stop()
                    } else if (voiceLoop.mode == VoiceLoop.Mode.STOPPED && activeTuneGraph == null) {
                        voiceLoop.startWake()
                    }
                }
                dockMuseDot.visibility = if (state.connected) View.VISIBLE else View.GONE
                menuCallBtn.alpha = if (state.paired) 1f else 0.45f
                menuPhotoBtn.alpha = if (state.connected) 1f else 0.45f
                if (inCall) {
                    if (waitingForMuse && state.unreachable) callPhaseView.text = "再接続中・聞いているよ"
                    when {
                        !state.paired -> endMuseCall("Muse の登録を確認してください")
                        waitingForMuse && state.connected -> launchConnectedCall()
                        waitingForMuse && !retriedConnection && muse.retryIfWaiting() -> retriedConnection = true
                        !waitingForMuse && !state.connected && !muse.isInCall() ->
                            endMuseCall("Muse との接続が切れました")
                    }
                }
                if (prev?.paired == false && state.paired) {
                    if (museDialog?.isShowing == true) {
                        dismissActiveDialog()
                    }
                    setMenuOpen(false)
                    showSubtitle("Muse とのペアリングが完了しました！接続しています…", 5500L)
                    return
                }
                if (prev?.connected == false && state.connected && !inCall && !busy && !captions.isShown && !inDarkRoom()) {
                    showSubtitle("Muse に接続しました", 3500L)
                }
                if (museDialog?.isShowing == true) {
                    val nextMode = when {
                        state.paired -> "paired"
                        state.pairing -> "pairing"
                        state.token -> "ready"
                        else -> "token"
                    }
                    if (nextMode != museDialogMode) {
                        showMuseDialog()
                    } else {
                        museDialogStatus?.text = state.status.ifEmpty {
                            when {
                                state.connected -> "接続しました"
                                state.paired -> "接続確認中…"
                                state.pairing -> "Bluetooth 待機中 — スマホの Muse アプリで追加してください"
                                state.token -> "トークン登録済み"
                                else -> "未接続"
                            }
                        }
                        if (state.bleName.isNotEmpty()) museDialogBleName?.text = state.bleName
                        museDialogPhotoBtn?.apply { isEnabled = state.connected; alpha = if (state.connected) 1f else 0.45f }
                    }
                } else if (state.pairing && activeDialog == null) {
                    showMuseDialog()
                }
            }
            override fun onCallEvent(event: String, text: String) {
                handleMuseCallEvent(event, text)
            }
            override suspend fun onDeviceSkill(name: String, args: JSONObject): JSONObject {
                return when (name) {
                    "media.status" -> music.perform("status")
                    "media.control" -> music.perform(args.getString("action"))
                    "chat.confirm" -> confirmChat(args.getString("name"))
                    else -> executeMuseSkill(name, args)
                }
            }
        }

        voiceLoop.listener = object : VoiceLoop.Listener {
            override fun onWakeDetected() {
                if (!muse.soundPlaying) onWakeTriggered()
            }
            override fun onListenTick(secondsLeft: Int) {
                if (listening) updateStandbyHint("聞いているよ ・ ${secondsLeft}秒")
            }
            override fun onUtterance(pcm16k: ShortArray) {
                if (!listening || !a.foreground || inCall || busy || hardwareMuted) return
                listening = false
                if (cuesEnabled) speech.playCue("sent")
                handleUtterance(pcm16k)
            }
            override fun onListenEnded(reason: String) {
                openingConversation = false
                if (!listening || !a.foreground || inCall || busy || hardwareMuted) return
                listening = false
                followTurnsLeft = 0
                sessionDeadline = 0L
                a.echo.duck(false)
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

    private fun inDarkRoom() = quietEnabled && a.echo.isDarkRoom()

    private fun wakeDisplayTemporarily() {
        nearbyUntil = SystemClock.elapsedRealtime() + 15_000L
        updateDimmer()
    }

    private fun onNearbyMotion() {
        if (!a.foreground || !cameraEnabled || !camera.running) return
        val dark = inDarkRoom()
        if (dark) wakeDisplayTemporarily()
        if (!greetingEnabled) return
        val available = !dark && !hardwareMuted && !busy && !listening && !inCall && !menuOpen &&
            activeDialog == null && subtitleView.visibility != View.VISIBLE && !captions.isShown && !speech.speaking &&
            !muse.soundPlaying && !muse.endingCall() && a.hasWindowFocus()
        val local = java.time.ZonedDateTime.now()
        val line = greeting.onNearby(SystemClock.elapsedRealtime(), available, local) ?: return
        prefs.edit().putLong("lastGreetingMs", local.toInstant().toEpochMilli()).apply()
        val audio = a.getSystemService(android.media.AudioManager::class.java)
        if (!speakReplies || audio.isMusicActive) {
            live2d.playPose("smile", line.gesture)
            showSubtitle(line.text, 7000L)
            return
        }
        busy = true
        voiceLoop.stop()
        speakReply(line.text, fromVoice = false, greetingGesture = line.gesture)
    }

    private fun updateDimmer() {
        val now = SystemClock.elapsedRealtime()
        val shouldDim = inDarkRoom() && !menuOpen && !busy && !listening && !inCall &&
            activeDialog == null && subtitleView.visibility != View.VISIBLE && !captions.isShown && now >= nearbyUntil
        if (shouldDim == dimmerDark) return
        dimmerDark = shouldDim
        dimmerView.animate().cancel()
        live2d.coveredByStandby = false
        dimmerView.visibility = View.VISIBLE
        dimmerView.isClickable = shouldDim
        dimmerView.animate().alpha(if (shouldDim) 1f else 0f)
            .setDuration(if (shouldDim) 1000L else 220L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (dimmerDark) live2d.coveredByStandby = true
                else dimmerView.visibility = View.GONE
            }.start()
    }

    private fun updateSignalFrame(state: String) {
        signalFrame.setState(if (edgeEnabled) state else "", dimmerDark)
    }

    private fun onWakeTriggered() {
        if (muse.endingCall()) return
        if (!a.foreground || busy || listening || inCall || hardwareMuted || activeDialog != null) return
        ui.removeCallbacks(backgroundWake)
        setMenuOpen(false)
        if (muse.directCall && (museState ?: muse.currentState()).paired) startMuseCall()
        else beginVoiceTurn(follow = false)
    }

    private fun resetBurnInDrift() {
        nightClock.animate().translationX(0f).translationY(0f).setDuration(600L).start()
        standbyCol.animate().translationX(0f).translationY(0f).setDuration(600L).start()
        museCard.animate().translationX(0f).translationY(0f).setDuration(600L).start()
    }

    private fun hideMuseCard() {
        cardHideTask?.let { ui.removeCallbacks(it) }
        cardHideTask = null
        museCard.visibility = View.GONE
    }

    private fun clearPendingAiPose() {
        pendingAiPoseTask?.let { ui.removeCallbacks(it) }
        pendingAiPoseTask = null
        pendingAiPose = null
    }

    private fun flushPendingAiPose() {
        pendingAiPoseTask?.let { ui.removeCallbacks(it) }
        pendingAiPoseTask = null
        val cmd = pendingAiPose ?: return
        pendingAiPose = null
        if (aiAvatarEnabled) {
            live2d.playPose(cmd.expression, cmd.gesture, cmd.intensity, cmd.nextGesture)
        }
    }

    private fun applyAiAvatarCommand(cmd: KohakuSkills.AvatarCommand) {
        if (!aiAvatarEnabled) return
        clearPendingAiPose()
        // If Kohaku is about to start speaking (TTS preparing), sync motion to first audio chunk.
        val waitingSpeechStart = (busy || inCall) && !speech.speaking && !callSpeaking
        if (waitingSpeechStart) {
            pendingAiPose = cmd
            val fallback = Runnable { flushPendingAiPose() }
            pendingAiPoseTask = fallback
            ui.postDelayed(fallback, 1400L)
        } else {
            live2d.playPose(cmd.expression, cmd.gesture, cmd.intensity, cmd.nextGesture)
        }
    }

    private fun tickClockAndState() {
        val returnOnIdle = activeDialog?.returnOnIdle ?: menuOpen
        if (a.foreground && returnOnIdle && !panelTouchDown &&
            SystemClock.elapsedRealtime() - lastPanelInput >= 60_000L) {
            dismissActiveDialog()
            setMenuOpen(false)
        }
        val now = System.currentTimeMillis()
        val zone = TimeZone.getDefault()
        val minute = now / 60_000L
        if (minute != clockMinute || zone.id != clockZone) {
            clockMinute = minute
            clockZone = zone.id
            val instant = Date(now)
            val time = SimpleDateFormat("HH:mm", Locale.JAPAN).format(instant)
            standbyCol.setClock(SimpleDateFormat("M月d日 EEEE", Locale.JAPAN).format(instant), time)
            nightClock.text = time
            val hr = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            live2d.skyPhase = when (skyMode) {
                "day", "sunset", "night" -> skyMode
                else -> if (hr in 7..15) "day" else if (hr >= 19 || hr < 5) "night" else "sunset"
            }
            home.refreshLabels()
        }
        home.tick(now, a.foreground && !dimmerDark && !busy && !listening && !menuOpen &&
            !inCall && activeDialog == null, allowAutomatic = !hardwareMuted && !speech.speaking &&
            !captions.isShown && a.hasWindowFocus() && !inDarkRoom())

        if (burnInEnabled) {
            val bucket = SystemClock.elapsedRealtime() / 20_000L
            if (bucket != lastDriftBucket) {
                lastDriftBucket = bucket
                val phase = bucket * 0.27
                val sx = (sin(phase) * dp(12)).roundToInt().toFloat()
                val sy = (cos(phase * 0.73) * dp(8)).roundToInt().toFloat()
                nightClock.animate().translationX(sx).translationY(sy).setDuration(6000L).start()
                standbyCol.animate().translationX(sx).translationY(sy).setDuration(6000L).start()
                val cx = (cos(phase * 0.85) * dp(8)).roundToInt().toFloat()
                val cy = (sin(phase * 0.61) * dp(6)).roundToInt().toFloat()
                museCard.animate().translationX(cx).translationY(cy).setDuration(6000L).start()
            }
        }
        updateDimmer()
    }

    private fun syncMuteState() {
        val muted = WakeService.muted(a)
        if (muted == hardwareMuted) return
        hardwareMuted = muted
        if (muted) {
            muse.muted()
            ui.removeCallbacks(backgroundWake)
            if (inCall) endMuseCall(null) else cancelTurn(silent = true)
            showSubtitle("本体のマイクはオフ", 3500L)
            voiceLoop.stop()
            updateSignalFrame("muted")
        } else {
            updateSignalFrame("")
            if (a.foreground) muse.resume()
            if (wakeEnabled && a.foreground && !busy && !inCall) voiceLoop.startWake()
        }
        updateStandbyHint()
    }

    private fun setMenuOpen(open: Boolean) {
        if (open) {
            home.cancelRefresh()
            ui.removeCallbacks(backgroundWake)
        }
        menuOpen = open
        resetPanelIdle()
        menuOverlay.visibility = if (open) View.VISIBLE else View.GONE
        standbyCol.visibility = if (open || inCall) View.INVISIBLE else View.VISIBLE
        updateDimmer()
    }

    private fun updateStandbyHint(custom: String? = null) {
        stopReplyBtn.visibility = if (speech.speaking) View.VISIBLE else View.GONE
    }

    // ---- Synchronized Live Subtitle ----

    private fun showSubtitle(text: String, durationMs: Long) {
        captionHideTask?.let { ui.removeCallbacks(it) }
        captionHideTask = null
        // Keep the full utterance beside the call controls, even on a 960 px screen.
        val bar = callBar.layoutParams as FrameLayout.LayoutParams
        val params = subtitleView.layoutParams as FrameLayout.LayoutParams
        val reserved = if (inCall) bar.leftMargin + bar.width + dp(12) else 0
        if (params.leftMargin != reserved) {
            params.leftMargin = reserved
            subtitleView.layoutParams = params
        }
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
        captions.clear()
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
            cancelTurn(silent = true)
            onWakeTriggered()
            return
        }
        if (busy || listening) {
            cancelTurn(silent = false)
            return
        }
        onWakeTriggered()
    }

    private fun beginVoiceTurn(follow: Boolean, newConversation: Boolean = false) {
        if (hardwareMuted || inCall || busy) return
        home.cancelRefresh()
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
        muse.stopSound()
        if (!follow) hideSubtitle()
        openingConversation = newConversation
        listening = true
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
        home.cancelRefresh()
        openingConversation = false
        ui.removeCallbacks(backgroundWake)
        turnEpoch++
        listening = false
        busy = false
        followTurnsLeft = 0
        sessionDeadline = 0L
        clearPendingAiPose()
        speech.stop()
        muse.stopRequests()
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

    private fun handleUtterance(pcm16k: ShortArray) {
        hideSubtitle()
        val newConversation = openingConversation
        openingConversation = false
        val turn = ++turnEpoch
        busy = true
        updateSignalFrame("thinking")
        updateStandbyHint("内容を確認中…")
        val ms = museState ?: muse.currentState()

        if (ms.paired && ms.voice) {
            updateStandbyHint("Muse に聞いています…")
            // Only the original audio is sent. The local transcript is for display, never a second request.
            CaptionWorker.submit(a.assets, pcm16k.copyOf(), {
                turn == turnEpoch && a.foreground && !inCall && !hardwareMuted && (busy || captions.isShown)
            }, captions::heard)
            val le = ByteArray(pcm16k.size * 2)
            for (i in pcm16k.indices) {
                le[i * 2] = (pcm16k[i].toInt() and 0xFF).toByte()
                le[i * 2 + 1] = ((pcm16k[i].toInt() ushr 8) and 0xFF).toByte()
            }
            val b64 = Base64.encodeToString(le, Base64.NO_WRAP)
            muse.ask("audio", "", b64, newConversation, chatLabel) { reply, error ->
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
                if (turn != turnEpoch || !a.foreground || inCall) return@post
                live2d.throttleAsr = false
                if (!busy) return@post
                if (heard.isEmpty()) {
                    finishTurnError("聞き取れませんでした。")
                } else {
                    handleTextTurn(heard, fromVoice = true, newConversation = newConversation)
                }
            }
        }
    }

    private fun handleTextTurn(line: String, fromVoice: Boolean, imageBase64: String = "", newConversation: Boolean = false) {
        home.cancelRefresh()
        val turn = ++turnEpoch
        busy = true
        if (imageBase64.isNotEmpty()) hideSubtitle()
        captions.heard(line)
        a.echo.duck(true)
        updateSignalFrame("thinking")

        if (!newConversation && imageBase64.isEmpty() && KohakuPolicy.isEndRequest(line)) {
            speakReply("またね！", fromVoice = false, local = true)
            return
        }
        if (!newConversation && imageBase64.isEmpty() && KohakuPolicy.isMuseCallRequest(line)) {
            cancelTurn(silent = true)
            startMuseCall()
            return
        }

        val ms = museState ?: muse.currentState()
        if (newConversation || imageBase64.isNotEmpty() || ms.paired) {
            updateStandbyHint("Muse に聞いています…")
            val verb = if (imageBase64.isNotEmpty()) "image" else "text"
            muse.ask(verb, line, imageBase64, newConversation, chatLabel) { reply, error ->
                if (!busy) return@ask
                if (error.isNotEmpty()) finishTurnError(error)
                else speakReply(reply, fromVoice = fromVoice)
            }
            return
        }

        io.execute {
            val localAns = runLocalCommand(line)
            if (localAns != null) {
                ui.post { if (turn == turnEpoch && busy) speakReply(localAns, fromVoice = fromVoice, local = true) }
                return@execute
            }
            ui.post { if (turn == turnEpoch && busy) speakReply("Muse と連携してから話しかけてね。", fromVoice = fromVoice, local = true) }
        }
    }

    private fun runLocalCommand(line: String): String? {
        val act = KohakuPolicy.parseLocalAction(line) ?: return null
        val st = a.echo.status()
        return when (act) {
            is KohakuPolicy.LocalAction.Time -> "今は${SimpleDateFormat("H時m分", Locale.JAPAN).format(Date())}だよ。"
            is KohakuPolicy.LocalAction.SetVolume -> {
                val v = a.echo.volumePercent(act.percent)
                if (v < 0) "音量を変更できませんでした。" else "音量を${v}パーセントにしたよ。"
            }
            is KohakuPolicy.LocalAction.DeltaVolume -> {
                val v = a.echo.volumePercent((st.optInt("volume") + act.delta).coerceIn(0, 100))
                if (v < 0) "音量を変更できませんでした。" else "音量を${v}パーセントにしたよ。"
            }
            is KohakuPolicy.LocalAction.Volume -> "音量は${st.optInt("volume")}パーセントだよ。"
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

    private fun speakReply(text: String, fromVoice: Boolean, greetingGesture: String? = null, local: Boolean = false) {
        fun display(words: String, durationMs: Long) {
            if (greetingGesture != null) showSubtitle(words, durationMs)
            else captions.reply(words, durationMs, local = local)
        }
        val clean = text.trim()
        if (clean.isEmpty()) { finishTurnError("返事を取得できませんでした。"); return }

        if (!speakReplies) {
            display(clean, 8500L)
            flushPendingAiPose()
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
                display(chunk, 0L)
                if (idx == 0) {
                    if (greetingGesture != null) live2d.playPose("smile", greetingGesture)
                    else flushPendingAiPose()
                }
            },
            onComplete = { lastChunk, failed ->
                if (!busy) return@speak
                if (failed) display(clean, 10_000L)
                else if (lastChunk.isNotEmpty()) display(lastChunk, 7000L)
                finishTurnDone(fromVoice)
            })
    }

    private fun finishTurnError(message: String) {
        captions.clear()
        busy = false
        followTurnsLeft = 0
        sessionDeadline = 0L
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

    private fun startMuseCall(video: Boolean = videoDefault, thread: String? = null) {
        if (muse.endingCall()) {
            showSubtitle(if (muse.needsConfirmation()) "端末設定で前の通話の終了を確認してください" else "前の通話の終了を確認中です", 4000L)
            return
        }
        if (!a.foreground || inCall || busy || hardwareMuted) return
        if (!a.has(Manifest.permission.RECORD_AUDIO)) {
            a.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 4)
            return
        }
        if (!(museState ?: muse.currentState()).paired) {
            showSubtitle("Muse と連携してください", 4500L)
            return
        }
        home.cancelRefresh()
        ui.removeCallbacks(backgroundWake)
        turnEpoch++
        listening = false
        voiceLoop.stop()
        speech.stop()
        hideSubtitle()
        clearPendingAiPose()
        muse.stopSound()
        inCall = true
        if (!muse.bufferCallInput()) {
            endMuseCall("通話を開始できませんでした")
            return
        }
        captions.position(callBar, true)
        if (video) {
            live2d.coveredByVideo = true
            videoPanel = VideoPanel(a).also {
                it.controlWidth = (callBar.layoutParams as FrameLayout.LayoutParams).let { bar ->
                    bar.width + bar.leftMargin
                }
                root.addView(it, root.indexOfChild(callBar), FrameLayout.LayoutParams(-1, -1))
            }
        }
        callTitle.text = if (video) "ビデオ通話" else "Muse 通話"
        pendingThread = thread
        waitingForMuse = true
        callReady = false
        callSpeaking = false
        callEpoch++
        standbyCol.visibility = View.INVISIBLE
        callBar.visibility = View.VISIBLE
        callPhaseView.text = "接続中・聞いているよ"
        a.echo.duck(true)
        updateSignalFrame("thinking")
        updateDimmer()
        ui.postDelayed(callStartTimeout, 35_000L)
        retriedConnection = muse.ensureConnected()
        launchConnectedCall()
    }

    private fun launchConnectedCall() {
        if (!waitingForMuse || !inCall || !a.foreground || hardwareMuted) return
        if (!muse.isConnected) return
        waitingForMuse = false
        callPhaseView.text = "準備中・聞いているよ"
        ui.removeCallbacks(callStartTimeout)
        ui.postDelayed(callStartTimeout, 35_000L)
        muse.startCall(muse.callMinutes, videoPanel?.decoder, pendingThread) { error ->
            if (inCall) endMuseCall(if (error.isNotEmpty()) error else "通話を終了しました")
        }
    }

    private fun handleMuseCallEvent(event: String, text: String) {
        if (!inCall) return
        when (event) {
            "captureError" -> endMuseCall(text)
            "userCaption" -> captions.heard(text)
            "videoCaption" -> captions.reply(text, 12_000L)
            "ready" -> {
                callReady = true
                ui.removeCallbacks(callStartTimeout)
                if (cuesEnabled && muse.maskReadyCue()) speech.playCue("ready")
                callPhaseView.text = "聞いているよ"
                updateSignalFrame("listening")
            }
            "videoSpeaking" -> {
                callSpeaking = text == "true"
                callPhaseView.text = if (callSpeaking) "話しています" else "聞いているよ"
                updateSignalFrame(if (callSpeaking) "speaking" else "listening")
            }
            "count" -> if (!callSpeaking) {
                callPhaseView.text = if (text == "0") "聞いているよ" else "あと ${text} 秒"
            }
            "thinking" -> if (!callSpeaking) {
                callPhaseView.text = "考えています"
                updateSignalFrame("thinking")
            }
            "caption" -> if (!callSpeaking && !speakReplies) {
                captions.reply(text, 9000L, streaming = true)
            }
            "sayDone" -> if (speakReplies) speech.finishCall(text) else handleMuseCallEvent("say", text)
            "sayCancel" -> resetCallSpeech()
            "say", "sayFirst" -> {
                val ep = callEpoch
                if (!speakReplies) {
                    if (event == "sayFirst") return
                    captions.reply(text, 12_000L)
                    flushPendingAiPose()
                    muse.playedCallSpeech()
                    callPhaseView.text = "聞いているよ"
                    updateSignalFrame("listening")
                    return
                }
                callSpeaking = true
                callPhaseView.text = "声を準備中…"
                speech.speakCall(text, event == "sayFirst", voiceIndex,
                    onChunkStart = { chunk, idx ->
                        if (!inCall || ep != callEpoch) return@speakCall
                        callPhaseView.text = "話しています"
                        updateSignalFrame("speaking")
                        captions.reply(chunk, 0L)
                        if (idx == 0) flushPendingAiPose()
                    },
                    onComplete = { lastChunk, failed ->
                        if (!inCall || ep != callEpoch) return@speakCall
                        callSpeaking = false
                        if (failed) captions.reply(lastChunk.ifBlank { text }, 12_000L)
                        else if (lastChunk.isNotEmpty()) captions.reply(lastChunk, 8000L)
                        muse.playedCallSpeech()
                        callPhaseView.text = "聞いているよ"
                        updateSignalFrame("listening")
                    })
            }
        }
    }

    private fun bargeInMuseCall() {
        if (!inCall || !callReady) return
        resetCallSpeech()
        muse.stopSound()
        muse.interruptCall()
    }

    private fun resetCallSpeech() {
        callEpoch++
        callSpeaking = false
        clearPendingAiPose()
        live2d.stopPose()
        speech.stop()
        hideSubtitle()
        callPhaseView.text = "聞いているよ"
        updateSignalFrame("listening")
    }

    private fun endMuseCall(message: String?) {
        if (!inCall) return
        inCall = false
        pendingThread = null
        waitingForMuse = false
        callReady = false
        ui.removeCallbacks(callStartTimeout)
        callSpeaking = false
        callEpoch++
        clearPendingAiPose()
        speech.stop()
        muse.stopRequests()
        videoPanel?.let { it.close(); root.removeView(it) }
        videoPanel = null
        live2d.coveredByVideo = false
        callBar.visibility = View.GONE
        captions.clear()
        captions.position(callBar, false)
        standbyCol.visibility = if (menuOpen) View.INVISIBLE else View.VISIBLE
        live2d.stopPose()
        a.echo.duck(false)
        updateSignalFrame("")
        if (cuesEnabled && a.foreground && !hardwareMuted) speech.playCue("end")
        if (!message.isNullOrEmpty()) showSubtitle(message, 4500L)
        if (wakeEnabled && !hardwareMuted && a.foreground) {
            voiceLoop.suppress(700L)
            voiceLoop.startWake()
        }
        updateStandbyHint()
        updateDimmer()
    }

    private fun status() = deviceStatus(a)
        .put("sleep_active", dimmerDark)
        .put("home_widgets", home.slots())
        .put("camera_enabled", cameraEnabled).put("media_access", music.authorized())
        .put("live2d", Live2DNative.isAvailable()).put("avatar_enabled", aiAvatarEnabled)
        .put("burn_in_protection", burnInEnabled).put("wake_enabled", wakeEnabled)
        .put("in_call", inCall).put("call_ready", callReady)

    private fun health(): JSONObject {
        val link = muse.diagnostics()
        val mic = (voiceLoop.recording && voiceLoop.mode == VoiceLoop.Mode.WAKE) || WakeService.listening()
        val issues = org.json.JSONArray()
        if (!link.optBoolean("paired")) issues.put("not_paired")
        else if (!link.optBoolean("control_connected")) issues.put("control_offline")
        if (muse.needsConfirmation()) issues.put("end_confirmation_needed")
        else if (link.optBoolean("pending_end")) issues.put("retrying_end")
        if (wakeEnabled && a.foreground && !busy && !listening && !inCall && !muse.endingCall() && !mic)
            issues.put(if (WakeService.muted(a)) "muted" else "wake_inactive")
        return status().put("muse", link).put("issues", issues)
            .put("wake_listening", mic).put("wake_background", WakeService.listening())
            .put("wake_threshold", wakeThreshold.toDouble()).put("wake_sdk", MultiWake.sdkAvailable)
            .put("custom_wake", FamilyWake.activeName != null)
            .put("wake_character", MultiWake.names(a).isNotEmpty())
            .put("wake_templates_building", MultiWake.building)
            .put("video_default", videoDefault)
            .put("wake_boot", prefs.getBoolean("wakeBoot", true))
            .put("background_enabled", prefs.getBoolean("wakeBackground", false))
            .put("last_wake", MultiWake.lastHit)
            .put("last_wake_age_seconds", if (MultiWake.lastHitMs == 0L) -1L else (SystemClock.elapsedRealtime()-MultiWake.lastHitMs)/1000)
            .put("audio_mode", voiceLoop.mode.name).put("local_speech", LocalSpeech.isAvailable())
            .put("waiting_for_muse", waitingForMuse).put("speaking", callSpeaking)
    }

    @Suppress("DEPRECATION")
    fun admin(action: String, intent: Intent): JSONObject {
        fun fail(reason: String) = JSONObject().put("error", reason)
        when (action) {
            "STATUS" -> return status()
            "HEALTH" -> return health()
            "END_CALL" -> {
                if (!inCall) return fail("no_call")
                endMuseCall(null)
            }
            "INTERRUPT" -> {
                if (!inCall || !callReady) return fail("not_ready")
                bargeInMuseCall()
            }
            "SET_WAKE" -> {
                if (intent.extras?.get("enabled") !is Boolean) return fail("enabled_required")
                if (listening || busy || activeDialog != null) return fail("busy")
                wakeEnabled = intent.getBooleanExtra("enabled", false)
            }
            "RECONNECT" -> {
                if (inCall || busy || listening || muse.isBusy() || muse.currentState().pairing) return fail("busy")
                if (!muse.currentState().paired) return fail("not_paired")
                muse.reconnect()
            }
            "SET_CHAT" -> {
                val name = intent.getStringExtra("chat") ?: return fail("invalid_chat")
                if (activeDialog != null || busy || listening) return fail("busy")
                if (name !in muse.chatNames()) return fail("invalid_chat")
                home.cancelRefresh()
                muse.selectChat(name)
            }
            "PREPARE_CALL", "START_CALL" -> {
                if (!a.foreground || activeDialog != null || inCall || busy || listening) return fail("busy")
                home.cancelRefresh()
                if (muse.isBusy()) return fail("busy")
                if (muse.endingCall()) return fail("ending")
                if (!muse.currentState().paired) return fail("not_paired")
                if (WakeService.muted(a) || hardwareMuted || !a.has(Manifest.permission.RECORD_AUDIO)) return fail("mic_unavailable")
                if (action == "PREPARE_CALL") {
                    muse.prepareCall()
                    return JSONObject().put("accepted", action)
                }
                val mode = intent.getStringExtra("mode") ?: "voice"
                if (mode !in listOf("voice", "video")) return fail("invalid_mode")
                val thread = if (intent.hasExtra("chat")) {
                    val name = intent.getStringExtra("chat") ?: return fail("invalid_chat")
                    if (name !in muse.chatNames()) return fail("invalid_chat")
                    muse.threadFor(name)
                } else null
                setMenuOpen(false)
                startMuseCall(mode == "video", thread)
                if (!inCall) return fail("unavailable")
            }
            else -> return fail("unknown_action")
        }
        return JSONObject().put("accepted", action)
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
            "status" -> status()
            "health" -> health()
            "volume" -> {
                val actual = a.echo.volumePercent(reqInt("percent", 0, 100))
                if (actual < 0) throw IllegalStateException()
                JSONObject().put("percent", actual)
            }
            "avatar" -> {
                val cmd = KohakuSkills.parseAvatar(args)
                applyAiAvatarCommand(cmd)
                JSONObject()
                    .put("applied", aiAvatarEnabled)
                    .put("expression", cmd.expression)
                    .put("gesture", cmd.gesture)
                    .apply { if (cmd.nextGesture != null) put("next_gesture", cmd.nextGesture) }
            }
            "display.card" -> {
                val clear = args.optBoolean("clear", false)
                val title = args.optString("title", "").trim().take(48)
                val txt = if (clear) "" else reqStr("text", 400)
                val dur = if (!clear && args.has("duration_seconds") && !args.isNull("duration_seconds"))
                    reqInt("duration_seconds", 0, 86400) else 0
                home.route(args, title, txt, dur, clear)?.let { return it }
                if (clear) {
                    hideMuseCard()
                    return JSONObject().put("cleared", true)
                }
                museCardTitle.text = title.ifEmpty { "Muse" }
                museCardBody.text = txt
                museCard.visibility = View.VISIBLE
                cardHideTask?.let { ui.removeCallbacks(it) }
                cardHideTask = null
                if (dur > 0) {
                    val hide = Runnable { hideMuseCard() }
                    cardHideTask = hide
                    ui.postDelayed(hide, dur * 1000L)
                }
                JSONObject().put("displayed", true).put("pinned", dur == 0).put("title", museCardTitle.text.toString())
            }
            "notify" -> {
                val txt = reqStr("text", 160)
                val announce = a.foreground && activeDialog == null && !busy && !listening &&
                    !inCall && !speech.speaking && !inDarkRoom() && speakReplies
                museCardTitle.text = "Muse お知らせ"
                museCardBody.text = txt
                museCard.visibility = View.VISIBLE
                cardHideTask?.let { ui.removeCallbacks(it) }
                val hide = Runnable { hideMuseCard() }
                cardHideTask = hide
                ui.postDelayed(hide, 60_000L)
                if (announce) {
                    busy = true
                    captions.clear()
                    speakReply(txt, fromVoice = false)
                }
                JSONObject().put("displayed", true).put("speechRequested", announce)
            }
            else -> throw IllegalArgumentException()
        }
    }

    // ---- Native Dialogs (all strictly sized <= 754x368dp for Echo Show 5 787x393dp screen) ----

    private fun resetPanelIdle() {
        panelTouchDown = false
        lastPanelInput = SystemClock.elapsedRealtime()
    }

    // The menu and each Dialog have separate input dispatch paths. Observe events
    // before child buttons, scroll views and sliders consume them.
    private inner class PanelFrame : FrameLayout(a) {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            val handled = super.dispatchTouchEvent(event)
            // An unhandled DOWN on empty space won't be followed by an UP.
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> if (handled) panelTouchDown = true else resetPanelIdle()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> resetPanelIdle()
            }
            return handled
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            lastPanelInput = SystemClock.elapsedRealtime()
            return super.dispatchKeyEvent(event)
        }

        override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_SCROLL) lastPanelInput = SystemClock.elapsedRealtime()
            return super.dispatchGenericMotionEvent(event)
        }

        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            // A spinner's popup handles its own touches.
            if (hasWindowFocus && isShown) resetPanelIdle()
        }
    }

    // Software keyboards can commit text without sending key events to the dialog.
    private val panelTextWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            lastPanelInput = SystemClock.elapsedRealtime()
        }
        override fun afterTextChanged(s: Editable?) {}
    }

    private inner class PanelDialog(val returnOnIdle: Boolean) : Dialog(a)

    private fun dismissActiveDialog() {
        activeDialog?.dismiss()
        activeDialog = null
        museDialog = null
        museDialogMode = ""
        museDialogStatus = null
        museDialogBleName = null
        museDialogPhotoBtn = null
        activeTuneGraph = null
        activeTuneResult = null
    }

    private fun makeDialog(
        widthDp: Int, heightDp: Int = ViewGroup.LayoutParams.WRAP_CONTENT, returnOnIdle: Boolean = true
    ): Pair<Dialog, LinearLayout> {
        dismissActiveDialog()
        val d = PanelDialog(returnOnIdle)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            background = NativeUi.rounded(NativeUi.BG_PANEL, 20, a, 0x38FFFFFF, 1)
        }
        d.setContentView(PanelFrame().apply { addView(box) })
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
                NativeUi.spinner(a, voiceNames, voiceIndex) { voiceIndex = it }, tryBtn))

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

            addGap(right, NativeUi.rowContainer(a, "呼びかけ",
                NativeUi.pillButton(a, "呼び名", false, 9).apply { setOnClickListener { showWakeNames() } },
                NativeUi.toggleButton(a, wakeEnabled) { wakeEnabled = it }))
            addGap(right, NativeUi.rowContainer(a, FamilyWake.activeName ?: "標準の呼びかけ",
                NativeUi.pillButton(a, "声の登録", false, 9).apply { setOnClickListener { showFamilyWake() } }))
            val sensVals = listOf(1f, 6f, -1f)
            val sensIdx = sensVals.indexOfFirst { abs(it - wakeThreshold) < 0.1f }.let { if (it < 0) 0 else it }
            val tuneBtn = NativeUi.pillButton(a, "テスト", false, 9).apply { setOnClickListener { showWakeTuneDialog() } }
            addGap(right, NativeUi.rowContainer(a, "標準の感度",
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
            addGap(left, NativeUi.rowContainer(a, "ホーム画面",
                NativeUi.pillButton(a, "スマホで編集", false, 9).apply {
                    setOnClickListener { showPhoneQrDialog(PhoneSetup.Focus.HOME) }
                }))
            addGap(left, NativeUi.rowContainer(a, "暗い部屋でおやすみモード", NativeUi.toggleButton(a, quietEnabled) { quietEnabled = it }))
            val skies = listOf("auto", "day", "sunset", "night")
            addGap(left, NativeUi.rowContainer(a, "空の色",
                NativeUi.spinner(a, listOf("時刻に合わせる", "青空", "夕暮れ", "星空"), skies.indexOf(skyMode).coerceAtLeast(0)) { skyMode = skies[it] }))

            addGap(right, NativeUi.rowContainer(a, "カメラで動きを追う", NativeUi.toggleButton(a, cameraEnabled) {
                cameraEnabled = it
                greeting.reset(SystemClock.elapsedRealtime())
                prefs.edit().putBoolean("nativeCamera", it).apply()
                if (it) camera.start() else camera.stop()
            }))
            addGap(right, NativeUi.rowContainer(a, "席に戻ったときに挨拶", NativeUi.toggleButton(a, greetingEnabled) {
                greetingEnabled = it
            }))
            addGap(right, NativeUi.rowContainer(a, "焼き付き防止モーション", NativeUi.toggleButton(a, burnInEnabled) {
                burnInEnabled = it
            }))
            addGap(right, NativeUi.rowContainer(a, "Muse で Live2D を操作", NativeUi.toggleButton(a, aiAvatarEnabled) {
                aiAvatarEnabled = it
            }))
            val rots = listOf("auto", "portrait", "landscape")
            val curRot = prefs.getString("orientation", "auto") ?: "auto"
            addGap(right, NativeUi.rowContainer(a, "画面の向き",
                NativeUi.spinner(a, listOf("端末に合わせる", "縦向き", "横向き"), rots.indexOf(curRot).coerceAtLeast(0)) {
                    prefs.edit().putString("orientation", rots[it]).apply()
                    a.applyRotation(rots[it])
                }))
        }

        // Tab 2: Integrations (Muse-only)
        val pane2 = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(14))
            val ms = museState ?: muse.currentState()
            val mStatus = if (ms.connected) "接続中" else if (ms.paired) "接続確認中" else "未接続"
            addView(NativeUi.pillButton(a, "Muse 連携設定　（$mStatus）", primary = true, radiusDp = 14).apply {
                minHeight = dp(46)
                setOnClickListener { showMuseDialog() }
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
            muse.pc.load()?.let { pc ->
                val label = if (pc.address == null) "PCの起動" else "PCの起動・状態確認"
                addView(NativeUi.pillButton(a, label, false, 14).apply {
                    minHeight = dp(46)
                    setOnClickListener { showPcDialog() }
                }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
            }
            addView(NativeUi.pillButton(a, "スマホから設定（QR）", primary = false, radiusDp = 14).apply {
                minHeight = dp(46)
                setOnClickListener { showPhoneQrDialog() }
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
            addView(TextView(a).apply {
                text = "会話・家電操作（SwitchBot 等）・タイマー・予定・リストはすべて Muse 連携経由で動作します。"
                setTextColor(NativeUi.TEXT_SUB)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = NativeUi.uiFont(a)
                setPadding(dp(4), dp(2), dp(4), 0)
            })
        }

        // Tab 3: Device & Kiosk System
        val pane3 = twoColPane { left, right ->
            val boot = prefs.getBoolean("wakeBoot", true)
            val bg = prefs.getBoolean("wakeBackground", false)
            addGap(left, NativeUi.rowContainer(a, "電源オンで自動起動", NativeUi.toggleButton(a, boot) {
                prefs.edit().putBoolean("wakeBoot", it).apply()
            }))
            addGap(left, NativeUi.rowContainer(a, "キオスク常駐モード", NativeUi.toggleButton(a, a.isKioskMode()) {
                a.setKioskMode(it)
            }))
            addGap(left, NativeUi.rowContainer(a, "ほかのアプリでも待受", NativeUi.toggleButton(a, bg) {
                prefs.edit().putBoolean("wakeBackground", it).apply()
                WakeService.sync(a)
            }))
            val homeState = if (a.isDefaultHome()) "設定済み" else "未設定"
            val homeRow = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
            homeRow.addView(NativeUi.pillButton(a, "ホームアプリ（$homeState）", false, 11).apply {
                setOnClickListener { d.dismiss(); a.openHomeSettings() }
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6) })
            homeRow.addView(NativeUi.pillButton(a, "Android 設定", false, 11).apply {
                setOnClickListener { d.dismiss(); a.openSystemSettings() }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addGap(left, homeRow)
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

            val st = health()
            val link = st.getJSONObject("muse")
            if (muse.needsConfirmation()) {
                addGap(right, NativeUi.pillButton(a, "Muse で終話を確認済み・待受を再開", true).apply {
                    setOnClickListener { muse.confirmEnded(); showUnifiedSettingsDialog(3) }
                })
            }
            val up = st.optLong("uptime")
            val healthText = buildString {
                append(if (hardwareMuted) "マイク消音中" else if (wakeEnabled) "呼びかけオン" else "呼びかけオフ")
                append(if (st.optBoolean("network")) "　ネット接続あり\n" else "　オフライン\n")
                append("キオスク: ${if (a.isKioskMode()) "オン" else "オフ"} / ホーム: $homeState\n")
                append("空き ${st.optLong("free")} / ${st.optLong("total")} MB　起動 ${up / 3600}時間${(up / 60) % 60}分\n")
                append("こはく Link Native　${st.optString("version")}\n")
                append(if (link.optBoolean("control_connected")) "Muse 接続中" else "Muse 未接続")
                append(when {
                    link.optBoolean("pending_end") -> "　終話再送 " + link.optInt("end_attempts") + " 回"
                    link.optString("prewarm") == "ready" -> "　通話準備済み"
                    link.optString("prewarm") == "preparing" -> "　通話準備中"
                    else -> ""
                })
                append("　空き容量 " + st.optLong("storage_free_mb") + " MB\n")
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

    private fun openWidget(widget: HomeWidget) {
        if (busy || listening || inCall || activeDialog != null || !a.foreground || menuOpen) return
        when (widget.kind) {
            "music" -> showMusic()
            "status" -> showMuseDialog()
            else -> {
                val (dialog, box) = makeDialog(540, 322)
                home.show(widget, dialog, box) {
                    if (activeDialog === dialog) activeDialog = null
                    a.immersive()
                    updateDimmer()
                }
            }
        }
    }

    private fun showMusic() {
        val (d, box) = makeDialog(540)
        box.setPadding(dp(16), dp(16), dp(16), dp(16))
        val title = TextView(a).apply {
            setTextColor(NativeUi.TEXT_MAIN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = NativeUi.uiBoldFont(a)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val header = LinearLayout(a).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LinearLayout.LayoutParams(0, -2, 1f))
            addView(NativeUi.closeButton(a) { d.dismiss() })
        }
        addGap(box, header, 12)
        val row = LinearLayout(a)
        var errorUntil = 0L
        for ((key, text) in listOf("previous" to "前の曲", "play" to "再生", "pause" to "一時停止",
                "stop" to "停止", "next" to "次の曲")) {
            row.addView(NativeUi.pillButton(a, text, key == "play", 10).apply {
                setOnClickListener {
                    try {
                        music.perform(key)
                        errorUntil = 0L
                    } catch (e: Exception) {
                        errorUntil = SystemClock.elapsedRealtime() + 2500
                        title.text = (e as? CommandFailure)?.message ?: "音楽アプリを確認してください"
                    }
                }
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) })
        }
        addGap(box, row)
        val access = NativeUi.pillButton(a, "通知へのアクセスを設定", true).apply {
            setOnClickListener {
                try { a.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                catch (_: Exception) { title.text = "Android の通知設定を開けませんでした" }
            }
        }
        addGap(box, access)
        val stop = NativeUi.pillButton(a, "Muse の音を停止", false).apply {
            setOnClickListener { muse.stopSound() }
        }
        box.addView(stop)
        d.show()
        val update = object : Runnable {
            override fun run() {
                if (!d.isShowing) return
                val allowed = music.authorized()
                row.visibility = if (allowed) View.VISIBLE else View.GONE
                access.visibility = if (allowed) View.GONE else View.VISIBLE
                stop.visibility = if (muse.soundPlaying) View.VISIBLE else View.GONE
                if (SystemClock.elapsedRealtime() >= errorUntil) {
                    title.text = if (!allowed) "音楽アプリを操作" else try {
                        val now = music.perform("status")
                        listOf(now.optString("title").ifBlank { "曲名なし" }, now.optString("artist"))
                            .filter { it.isNotBlank() }.joinToString("  /  ")
                    } catch (e: Exception) {
                        (e as? CommandFailure)?.message ?: "音楽アプリを確認してください"
                    }
                }
                ui.postDelayed(this, 800L)
            }
        }
        update.run()
    }

    private suspend fun confirmChat(name: String): JSONObject = suspendCancellableCoroutine { cont ->
        if (activeDialog != null || !a.foreground || hardwareMuted) {
            cont.resume(JSONObject().put("approved", false))
            return@suspendCancellableCoroutine
        }
        val (d, box) = makeDialog(490)
        box.setPadding(dp(18), dp(18), dp(18), dp(18))
        addGap(box, TextView(a).apply {
            text = "「" + name + "」を作成し、次の会話から切り替えますか？\n送信内容　" + ChatBook.INTRO
            setTextColor(NativeUi.TEXT_MAIN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        }, 14)
        var approved = false
        addGap(box, NativeUi.pillButton(a, "送信して切り替える", true).apply {
            setOnClickListener { approved = true; d.dismiss() }
        })
        addGap(box, NativeUi.pillButton(a, "キャンセル", false).apply { setOnClickListener { d.dismiss() } })
        d.setOnDismissListener {
            if (activeDialog === d) activeDialog = null
            a.immersive()
            updateDimmer()
            if (cont.isActive) cont.resume(JSONObject().put("approved", approved))
        }
        cont.invokeOnCancellation { ui.post { if (d.isShowing) d.dismiss() } }
        d.show()
    }

    private fun showNewConversation() {
        val (d, box) = makeDialog(500, 340)
        box.setPadding(dp(14), dp(14), dp(14), dp(14))
        val rows = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        val selected = muse.selectedChat()
        for (name in muse.chatNames()) {
            addGap(rows, NativeUi.pillButton(a, name, name == selected).apply {
                setOnClickListener {
                    try {
                        muse.selectChat(name)
                        d.dismiss()
                        showMuseDialog()
                    } catch (e: CommandFailure) { showSubtitle(e.message, 3500L) }
                }
            })
        }
        box.addView(ScrollView(a).apply { addView(rows) }, LinearLayout.LayoutParams(-1, 0, 1f))
        val label = NativeUi.editField(a, "新しい会話の名前（任意）")
        label.addTextChangedListener(panelTextWatcher)
        addGap(box, label)
        addGap(box, NativeUi.pillButton(a, "声で新しい会話", true).apply {
            setOnClickListener {
                if (busy || inCall || listening || hardwareMuted) return@setOnClickListener
                chatLabel = try { muse.newName(label.text.toString()) } catch (e: CommandFailure) {
                    label.error = e.message
                    return@setOnClickListener
                }
                d.dismiss()
                setMenuOpen(false)
                beginVoiceTurn(follow = false, newConversation = true)
            }
        }, 8)
        addGap(box, NativeUi.pillButton(a, "キャンセル", false).apply {
            setOnClickListener { d.dismiss() }
        }, 6)
        d.show()
    }

    private fun showPcDialog() {
        val pc = muse.pc.load() ?: return
        val (d, box) = makeDialog(460, 208)
        box.setPadding(dp(16), dp(12), dp(16), dp(12))
        val head = LinearLayout(a).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(a).apply {
                text = "PC"
                typeface = NativeUi.uiBoldFont(a)
                setTextColor(NativeUi.TEXT_MAIN)
                textSize = 17f
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(NativeUi.pillButton(a, "スマホ設定").apply {
                setOnClickListener { showPhoneQrDialog(PhoneSetup.Focus.PC) }
            })
            addView(NativeUi.closeButton(a) { d.dismiss() },
                LinearLayout.LayoutParams(dp(34), dp(34)).apply { leftMargin = dp(10) })
        }
        addGap(box, head, 18)
        val message = TextView(a).apply {
            typeface = NativeUi.uiFont(a)
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(NativeUi.TEXT_ACCENT)
        }
        val actions = LinearLayout(a)
        fun action(title: String, wake: Boolean) {
            val button = NativeUi.pillButton(a, title, wake).apply {
                minHeight = dp(48)
                setOnClickListener {
                    fun enable(value: Boolean) {
                        for (i in 0 until actions.childCount) actions.getChildAt(i).isEnabled = value
                        actions.alpha = if (value) 1f else 0.55f
                    }
                    enable(false)
                    message.text = if (wake) "送信中…" else "確認中…"
                    io.execute {
                        val result = muse.pc.run(pc, wake)
                        ui.post {
                            if (!d.isShowing) return@post
                            enable(true)
                            message.text = result.message
                        }
                    }
                }
            }
            actions.addView(button, LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (actions.childCount > 0) leftMargin = dp(8)
            })
        }
        action("起動信号を送る", true)
        if (pc.address != null) action("状態確認", false)
        addGap(box, actions, 16)
        box.addView(message)
        d.show()
    }

    /** Exact one-minute steps without opening the software keyboard on the small display. */
    private fun callLimitRow(initial: Int): View {
        val minutes = TextView(a).apply {
            typeface = NativeUi.numFont(a)
            minWidth = dp(26)
            gravity = Gravity.CENTER
            textSize = 16f
            setTextColor(NativeUi.TEXT_ACCENT)
        }
        val unit = TextView(a).apply {
            typeface = NativeUi.uiFont(a)
            text = "分"
            setTextColor(NativeUi.TEXT_MAIN)
        }
        val down = NativeUi.pillButton(a, "−").apply { contentDescription = "1分短くする" }
        val up = NativeUi.pillButton(a, "＋").apply { contentDescription = "1分長くする" }
        val seek = SeekBar(a).apply {
            min = 1
            max = 60
            progress = initial
            minimumWidth = dp(100)
            contentDescription = "通話上限（分）"
        }
        fun refresh() {
            minutes.text = seek.progress.toString()
            down.isEnabled = seek.progress > seek.min
            up.isEnabled = seek.progress < seek.max
            down.alpha = if (down.isEnabled) 1f else 0.4f
            up.alpha = if (up.isEnabled) 1f else 0.4f
        }
        refresh()
        down.setOnClickListener { seek.incrementProgressBy(-1) }
        up.setOnClickListener { seek.incrementProgressBy(1) }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            private var dragging = false
            override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                refresh()
                if (!dragging) muse.updateOptions(callMinutes = value)
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                dragging = false
                muse.updateOptions(callMinutes = bar.progress)
            }
        })
        return NativeUi.rowContainer(a, "通話上限", down, seek, up, minutes, unit).also {
            seek.layoutParams = (seek.layoutParams as LinearLayout.LayoutParams).apply { width = dp(105) }
        }
    }

    private fun showMuseDialog() {
        val ms = muse.currentState()
        val mode = when {
            ms.paired -> "paired"
            ms.pairing -> "pairing"
            ms.token -> "ready"
            else -> "token"
        }
        val (d, box) = makeDialog(if (ms.paired) 754 else 620, 368)
        museDialog = d
        museDialogMode = mode

        val titleText = when (mode) {
            "token" -> "Muse セットアップ（1 / 2）"
            "ready" -> "Muse セットアップ（2 / 2）"
            "pairing" -> "Muse ペアリング待機中（2 / 2）"
            else -> "Muse"
        }
        val statusLabel = TextView(a).apply {
            text = ms.status.ifEmpty {
                when (mode) {
                    "paired" -> if (ms.connected) "接続しました" else "接続確認中…"
                    "pairing" -> "Bluetooth 待機中 — スマホの Muse アプリで追加してください"
                    "ready" -> "トークン登録済み"
                    else -> "未接続"
                }
            }
            setTextColor(NativeUi.TEXT_ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = NativeUi.uiFont(a)
        }
        museDialogStatus = statusLabel

        val head = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(12), dp(6))
            addView(TextView(a).apply {
                text = titleText
                setTextColor(NativeUi.TEXT_MAIN)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
                typeface = NativeUi.uiBoldFont(a)
                setPadding(0, 0, dp(10), 0)
            })
            addView(statusLabel, LinearLayout.LayoutParams(0, -2, 1f))
            addView(NativeUi.closeButton(a) { d.dismiss() })
        }
        box.addView(head)

        if (!ms.paired) {
            val content = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(4), dp(18), dp(12))
            }
            fun stepCard(title: String, lines: List<String>): LinearLayout =
                LinearLayout(a).apply {
                    orientation = LinearLayout.VERTICAL
                    background = NativeUi.rounded(NativeUi.BG_ROW, 12, a, 0x26FFFFFF, 1)
                    setPadding(dp(12), dp(9), dp(12), dp(9))
                    addView(TextView(a).apply {
                        text = title
                        setTextColor(NativeUi.TEXT_ACCENT)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        typeface = NativeUi.uiBoldFont(a)
                    })
                    addView(TextView(a).apply {
                        text = lines.joinToString("\n")
                        setTextColor(NativeUi.TEXT_MAIN)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        typeface = NativeUi.uiFont(a)
                        setLineSpacing(dp(3).toFloat(), 1f)
                        setPadding(0, dp(4), 0, 0)
                    })
                }

            when (mode) {
                "pairing" -> {
                    val bleBox = LinearLayout(a).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = NativeUi.rounded(0xFF2C264C.toInt(), 12, a, 0x66FFDEC7, 1)
                        setPadding(dp(14), dp(8), dp(14), dp(8))
                    }
                    val bleNameView = TextView(a).apply {
                        text = ms.bleName.ifEmpty { "準備中…" }
                        setTextColor(NativeUi.TEXT_ACCENT)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                        typeface = NativeUi.numFont(a)
                    }
                    museDialogBleName = bleNameView
                    bleBox.addView(TextView(a).apply {
                        text = "端末名："
                        setTextColor(NativeUi.TEXT_SUB)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        typeface = NativeUi.uiFont(a)
                    })
                    bleBox.addView(bleNameView, LinearLayout.LayoutParams(0, -2, 1f))
                    addGap(content, bleBox, 8)

                    addGap(content, stepCard("スマホ側での操作手順", listOf(
                        "1. スマホの「Muse」アプリを開き、「設定 → デバイス → 開発者モード」でコミュニティ端末を許可",
                        "2.「設定 → デバイス → ＋（デバイスを追加）」をタップ",
                        "3. 見つかった一覧から上の端末名（${ms.bleName.ifEmpty { "MuseGadget…" }}）を選んで登録",
                        "※ 登録が終わるまでこの画面を閉じないでください（最大10分間待機）。"
                    )), 10)

                    addGap(content, NativeUi.pillButton(a, "受付を終了", false).apply {
                        minHeight = dp(38)
                        setOnClickListener { muse.cancelPairing() }
                    })
                }
                "ready" -> {
                    addGap(content, stepCard("次の手順（Bluetooth ペアリング）", listOf(
                        "1. 下の「ペアリング開始」を押すと、この端末が Bluetooth で検出可能になります",
                        "2. スマホの Muse アプリで「設定 → デバイス → 開発者モード」からコミュニティ端末を許可",
                        "3.「設定 → デバイス → ＋」から表示された端末名（MuseGadget…）を選んで連携を完了します"
                    )), 10)
                    val errView = TextView(a).apply {
                        setTextColor(0xFFFFDBAD.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f); typeface = NativeUi.uiFont(a)
                    }
                    val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
                    row.addView(NativeUi.pillButton(a, "ペアリング開始", true).apply {
                        minHeight = dp(42)
                        setOnClickListener {
                            val err = muse.startPairing()
                            if (err != null) errView.text = err
                        }
                    }, LinearLayout.LayoutParams(0, -2, 2f).apply { rightMargin = dp(8) })
                    row.addView(NativeUi.pillButton(a, "トークンやり直し", false).apply {
                        minHeight = dp(42)
                        setOnClickListener { muse.clearToken() }
                    }, LinearLayout.LayoutParams(0, -2, 1f))
                    addGap(content, row, 6)
                    addGap(content, errView)
                }
                else -> {
                    addGap(content, stepCard("手順 1：SDK トークンを登録", listOf(
                        "1. 下の「スマホでトークンを登録（QR）」を押してスマホで読み取ります",
                        "2. スマホ画面のリンクから Muse SDK トークン（mgst_…）を取得して送信します",
                        "3. 保存後、そのまま Bluetooth でスマホの Muse アプリとペアリングします"
                    )), 8)
                    addGap(content, NativeUi.pillButton(a, "スマホでトークンを登録（QR）", true).apply {
                        minHeight = dp(40)
                        setOnClickListener { showPhoneQrDialog(PhoneSetup.Focus.MUSE) }
                    }, 8)
                    val tokenInput = NativeUi.editField(a, "mgst_…（本体で直接入力する場合）", password = true)
                    tokenInput.addTextChangedListener(panelTextWatcher)
                    val errView = TextView(a).apply {
                        setTextColor(0xFFFFDBAD.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f); typeface = NativeUi.uiFont(a)
                    }
                    val directRow = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
                    directRow.addView(tokenInput, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
                    directRow.addView(NativeUi.pillButton(a, "登録してペアリング", false).apply {
                        setOnClickListener {
                            val err = muse.startPairing(tokenInput.text.toString())
                            if (err != null) errView.text = err
                        }
                    })
                    addGap(content, directRow, 4)
                    addGap(content, errView)
                }
            }
            box.addView(ScrollView(a).apply {
                isVerticalScrollBarEnabled = false
                addView(content)
            }, LinearLayout.LayoutParams(-1, 0, 1f))
            d.show()
            return
        }

        // Paired: 2-column layout fits all controls on ONE screen
        val body = twoColPane { left, right ->
            val actions = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
            // A paired device can already capture the question while reconnecting.
            val talkBtn = NativeUi.iconPillButton(a, "call", "通話する", true, 11).apply {
                setOnClickListener { d.dismiss(); setMenuOpen(false); startMuseCall() }
            }
            val photoBtn = NativeUi.iconPillButton(a, "camera", "写真で質問", false, 11).apply {
                isEnabled = ms.connected
                alpha = if (ms.connected) 1f else 0.45f
                setOnClickListener { d.dismiss(); setMenuOpen(false); openPhotoDialog() }
            }
            museDialogPhotoBtn = photoBtn
            actions.addView(talkBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
            actions.addView(photoBtn, LinearLayout.LayoutParams(0, -2, 1f))
            addGap(left, actions, 7)

            addGap(left, NativeUi.rowContainer(a, ms.chatName, NativeUi.pillButton(a, "会話を切替", false, 9).apply {
                setOnClickListener { d.dismiss(); showNewConversation() }
            }), 6)
            addGap(left, NativeUi.rowContainer(a, "音声認識",
                NativeUi.spinner(a, listOf("Muse 音声送信", "端末内文字化"), if (ms.voice) 0 else 1) {
                    muse.updateOptions(voice = it == 0)
                }), 6)
            addGap(left, callLimitRow(ms.callMinutes), 6)

            addGap(right, NativeUi.rowContainer(a, "通常の通話", NativeUi.spinner(a,
                listOf("音声", "ビデオ"), if (videoDefault) 1 else 0) { videoDefault = it == 1 }), 6)
            addGap(right, NativeUi.rowContainer(a, "呼びかけで即リアルタイム通話",
                NativeUi.toggleButton(a, ms.directCall) { muse.updateOptions(directCall = it) }), 6)
            addGap(right, NativeUi.rowContainer(a, "待受中も Muse から端末を操作",
                NativeUi.toggleButton(a, ms.remote) { muse.updateOptions(remote = it) }), 6)
            addGap(right, NativeUi.rowContainer(a, "Muse の通知を表示・読み上げ",
                NativeUi.toggleButton(a, ms.notify) { muse.updateOptions(notify = it) }), 6)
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

    private var phoneQrImage: ImageView? = null
    private var phoneQrHint: TextView? = null
    private var phoneQrDialog: Dialog? = null

    private fun buildPhoneSnapshot(): JSONObject {
        val ms = muse.currentState()
        return JSONObject()
            .put("home", home.snapshot())
            .put("voiceIndex", voiceIndex)
            .put("volume", a.echo.volume())
            .put("gainDb", a.echo.gainDb())
            .put("speakReplies", speakReplies)
            .put("duck", a.echo.isDuckEnabled())
            .put("cuesEnabled", cuesEnabled)
            .put("wakeReading", prefs.getString("wakeReading", ""))
            .put("wakeEnabled", wakeEnabled)
            .put("wakeThreshold", wakeThreshold.toDouble())
            .put("listenLimitSec", listenLimitSec)
            .put("edgeEnabled", edgeEnabled)
            .put("followEnabled", followEnabled)
            .put("followMinutes", followMinutes)
            .put("followSilenceSec", followSilenceSec)
            .put("quietEnabled", quietEnabled)
            .put("skyMode", skyMode)
            .put("orientation", prefs.getString("orientation", "auto") ?: "auto")
            .put("cameraEnabled", cameraEnabled)
            .put("greetingEnabled", greetingEnabled)
            .put("burnInEnabled", burnInEnabled)
            .put("aiAvatarEnabled", aiAvatarEnabled)
            .put("wakeBoot", prefs.getBoolean("wakeBoot", true))
            .put("kioskMode", a.isKioskMode())
            .put("wakeBackground", prefs.getBoolean("wakeBackground", false))
            .put("museVoice", ms.voice)
            .put("museCallMinutes", ms.callMinutes)
            .put("chatNames", org.json.JSONArray(if (ms.paired) muse.chatNames() else emptyList<String>()))
            .put("chatName", ms.chatName)
            .put("videoDefault", videoDefault)
            .put("museDirectCall", ms.directCall)
            .put("museRemote", ms.remote)
            .put("museNotify", ms.notify)
            .put("hasMuseToken", ms.token)
            .put("pc", muse.pc.registration().snapshot())
            .put("musePaired", ms.paired)
    }

    private fun validatePhonePatch(p: JSONObject): String {
        val allowed = setOf(
            "home", "pc", "museToken", "chatName", "videoDefault", "museVoice", "museCallMinutes", "museDirectCall", "museRemote", "museNotify",
            "voiceIndex", "volume", "gainDb", "speakReplies", "duck", "cuesEnabled",
            "wakeEnabled", "wakeReading", "wakeThreshold", "listenLimitSec", "edgeEnabled", "followEnabled", "followMinutes", "followSilenceSec",
            "quietEnabled", "skyMode", "orientation",
            "cameraEnabled", "greetingEnabled", "burnInEnabled", "aiAvatarEnabled",
            "wakeBoot", "kioskMode", "wakeBackground"
        )
        val lines = ArrayList<String>()
        fun boolVal(k: String): Boolean {
            val v = p.get(k)
            if (v !is Boolean) throw IllegalArgumentException()
            return v
        }
        fun intVal(k: String, valid: Set<Int>): Int {
            val v = p.get(k)
            if (v !is Number || v.toDouble() != v.toInt().toDouble() || v.toInt() !in valid) throw IllegalArgumentException()
            return v.toInt()
        }
        fun intRange(k: String, lo: Int, hi: Int): Int {
            val v = p.get(k)
            if (v !is Number || v.toDouble() != v.toInt().toDouble() || v.toInt() !in lo..hi) throw IllegalArgumentException()
            return v.toInt()
        }
        fun strVal(k: String, valid: Set<String>): String {
            val v = p.get(k)
            if (v !is String || v !in valid) throw IllegalArgumentException()
            return v
        }
        fun onOff(b: Boolean) = if (b) "オン" else "オフ"

        val it = p.keys()
        while (it.hasNext()) {
            val k = it.next()
            if (k !in allowed) throw IllegalArgumentException()
        }
        if (p.has("museToken")) {
            val tok = p.optString("museToken", "")
            if (!muse.validToken(tok)) throw IllegalArgumentException()
            lines.add("Muse SDK トークン（保存後にペアリングします）")
        }
        if (p.has("home")) lines.add(HomeLayout.parse(p.getJSONObject("home")).summary())
        if (p.has("pc")) lines.add(muse.pc.registration().propose(p.getJSONObject("pc")).summary())
        if (p.has("museVoice")) lines.add("音声認識　" + if (boolVal("museVoice")) "Muse 音声送信" else "端末内文字化")
        if (p.has("museCallMinutes")) lines.add("通話時間の上限　${intRange("museCallMinutes", 1, 60)}分")
        if (p.has("chatName")) {
            require(!p.has("museToken") && muse.currentState().paired)
            lines.add("会話先　" + strVal("chatName", muse.chatNames().toSet()))
        }
        if (p.has("videoDefault")) lines.add("ビデオ通話　" + onOff(boolVal("videoDefault")))
        if (p.has("museDirectCall")) lines.add("呼びかけで即リアルタイム通話　${onOff(boolVal("museDirectCall"))}")
        if (p.has("museRemote")) lines.add("待受中も Muse から端末を操作　${onOff(boolVal("museRemote"))}")
        if (p.has("museNotify")) lines.add("Muse の通知を表示・読み上げ　${onOff(boolVal("museNotify"))}")

        if (p.has("voiceIndex")) lines.add("こはくの声　" + voiceNames[intRange("voiceIndex", 0, voiceNames.lastIndex)])
        if (p.has("volume")) lines.add("音量　${intRange("volume", 0, 100)}%")
        if (p.has("gainDb")) {
            val g = intVal("gainDb", setOf(-6, -3, 0, 3, 6, 9))
            lines.add("声の大きさ　" + if (g == 0) "標準" else String.format(Locale.US, "%+d dB", g))
        }
        if (p.has("speakReplies")) lines.add("返事を読み上げる　${onOff(boolVal("speakReplies"))}")
        if (p.has("duck")) lines.add("話す間は音楽を下げる　${onOff(boolVal("duck"))}")
        if (p.has("cuesEnabled")) lines.add("合図音　${onOff(boolVal("cuesEnabled"))}")
        if (p.has("wakeReading")) {
            val reading = WakeNames.reading(p.get("wakeReading") as? String ?: throw IllegalArgumentException())
            lines.add("呼び名の読み　" + reading.ifEmpty { "自動" })
        }
        if (p.has("wakeEnabled")) lines.add("呼びかけ　${onOff(boolVal("wakeEnabled"))}")
        if (p.has("wakeThreshold")) {
            val raw = p.get("wakeThreshold")
            if (raw !is Number || !raw.toDouble().isFinite() || raw.toDouble() < -3.0 || raw.toDouble() > 9.0) throw IllegalArgumentException()
            lines.add(String.format(Locale.US, "呼びかけ感度ライン　%.2f", raw.toDouble()))
        }
        if (p.has("listenLimitSec")) lines.add("聞き取り待ち　${intVal("listenLimitSec", setOf(7, 9, 15, 30))}秒")
        if (p.has("edgeEnabled")) lines.add("画面の縁を表示　${onOff(boolVal("edgeEnabled"))}")
        if (p.has("followEnabled")) lines.add("返事の後も続けて会話　${onOff(boolVal("followEnabled"))}")
        if (p.has("followMinutes")) {
            val m = intVal("followMinutes", setOf(0, 30, 60))
            lines.add("連続上限　" + if (m == 0) "6発話" else "${m}分")
        }
        if (p.has("followSilenceSec")) {
            val s = intVal("followSilenceSec", setOf(7, 15, 30, 60, 300))
            lines.add("無言終了　" + if (s >= 60) "${s / 60}分" else "${s}秒")
        }

        if (p.has("quietEnabled")) lines.add("おやすみモード　${onOff(boolVal("quietEnabled"))}")
        if (p.has("skyMode")) {
            val v = strVal("skyMode", setOf("auto", "day", "sunset", "night"))
            lines.add("空の色　" + when (v) { "day" -> "青空"; "sunset" -> "夕暮れ"; "night" -> "星空"; else -> "時刻に合わせる" })
        }
        if (p.has("orientation")) {
            val v = strVal("orientation", setOf("auto", "portrait", "landscape"))
            lines.add("画面の向き　" + when (v) { "portrait" -> "縦向き"; "landscape" -> "横向き"; else -> "端末に合わせる" })
        }
        if (p.has("cameraEnabled")) lines.add("カメラで動きを追う　${onOff(boolVal("cameraEnabled"))}")
        if (p.has("greetingEnabled")) lines.add("席に戻ったときに挨拶　${onOff(boolVal("greetingEnabled"))}")
        if (p.has("burnInEnabled")) lines.add("焼き付き防止モーション　${onOff(boolVal("burnInEnabled"))}")
        if (p.has("aiAvatarEnabled")) lines.add("Muse で Live2D を操作　${onOff(boolVal("aiAvatarEnabled"))}")

        if (p.has("wakeBoot")) lines.add("電源オンで自動起動　${onOff(boolVal("wakeBoot"))}")
        if (p.has("kioskMode")) lines.add("キオスク常駐モード　${onOff(boolVal("kioskMode"))}")
        if (p.has("wakeBackground")) lines.add("ほかのアプリでも待受　${onOff(boolVal("wakeBackground"))}")

        if (lines.isEmpty()) throw IllegalArgumentException()
        return lines.joinToString("\n")
    }

    private fun applyPhonePatch(p: JSONObject) {
        val nextHome = if (p.has("home")) HomeLayout.parse(p.getJSONObject("home")) else null
        if (p.has("chatName")) {
            // PhoneSetup applies on its worker. Report stale choices before claiming success.
            val name = p.getString("chatName")
            if (Looper.myLooper() == Looper.getMainLooper()) muse.selectChat(name)
            else kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.Main) { muse.selectChat(name) }
        }
        if (p.has("pc")) muse.pc.save(muse.pc.registration().propose(p.getJSONObject("pc")))
        ui.post {
            if (nextHome != null) {
                home.apply(nextHome)
                setMenuOpen(false)
            }
            if (p.has("voiceIndex")) voiceIndex = p.getInt("voiceIndex")
            if (p.has("volume")) a.echo.volumePercent(p.getInt("volume"))
            if (p.has("gainDb") || p.has("duck")) {
                val g = if (p.has("gainDb")) p.getInt("gainDb") else a.echo.gainDb()
                val d = if (p.has("duck")) p.getBoolean("duck") else a.echo.isDuckEnabled()
                a.echo.audioOptions(g, d)
            }
            if (p.has("speakReplies")) speakReplies = p.getBoolean("speakReplies")
            if (p.has("cuesEnabled")) cuesEnabled = p.getBoolean("cuesEnabled")
            if (p.has("wakeThreshold")) wakeThreshold = p.getDouble("wakeThreshold").toFloat()
            if (p.has("wakeReading")) setReading(p.getString("wakeReading"))
            if (p.has("wakeEnabled")) wakeEnabled = p.getBoolean("wakeEnabled")
            if (p.has("listenLimitSec")) listenLimitSec = p.getInt("listenLimitSec")
            if (p.has("edgeEnabled")) edgeEnabled = p.getBoolean("edgeEnabled")
            if (p.has("followEnabled")) followEnabled = p.getBoolean("followEnabled")
            if (p.has("followMinutes")) followMinutes = p.getInt("followMinutes")
            if (p.has("followSilenceSec")) followSilenceSec = p.getInt("followSilenceSec")

            if (p.has("quietEnabled")) quietEnabled = p.getBoolean("quietEnabled")
            if (p.has("skyMode")) skyMode = p.getString("skyMode")
            if (p.has("orientation")) {
                val rot = p.getString("orientation")
                prefs.edit().putString("orientation", rot).apply()
                a.applyRotation(rot)
            }
            if (p.has("cameraEnabled")) {
                val on = p.getBoolean("cameraEnabled")
                cameraEnabled = on
                greeting.reset(SystemClock.elapsedRealtime())
                prefs.edit().putBoolean("nativeCamera", on).apply()
                if (on) camera.start() else camera.stop()
            }
            if (p.has("greetingEnabled")) greetingEnabled = p.getBoolean("greetingEnabled")
            if (p.has("burnInEnabled")) burnInEnabled = p.getBoolean("burnInEnabled")
            if (p.has("aiAvatarEnabled")) aiAvatarEnabled = p.getBoolean("aiAvatarEnabled")

            if (p.has("wakeBoot")) prefs.edit().putBoolean("wakeBoot", p.getBoolean("wakeBoot")).apply()
            if (p.has("kioskMode")) a.setKioskMode(p.getBoolean("kioskMode"))
            if (p.has("wakeBackground")) {
                prefs.edit().putBoolean("wakeBackground", p.getBoolean("wakeBackground")).apply()
                WakeService.sync(a)
            }

            if (p.has("videoDefault")) videoDefault = p.getBoolean("videoDefault")
            if (p.has("museVoice") || p.has("museCallMinutes") ||
                p.has("museDirectCall") || p.has("museRemote") || p.has("museNotify")) {
                muse.updateOptions(
                    voice = if (p.has("museVoice")) p.getBoolean("museVoice") else null,
                    directCall = if (p.has("museDirectCall")) p.getBoolean("museDirectCall") else null,
                    remote = if (p.has("museRemote")) p.getBoolean("museRemote") else null,
                    notify = if (p.has("museNotify")) p.getBoolean("museNotify") else null,
                    callMinutes = if (p.has("museCallMinutes")) p.getInt("museCallMinutes") else null
                )
            }
        }
    }

    private fun showPhoneQrDialog(focus: PhoneSetup.Focus = PhoneSetup.Focus.DEFAULT) {
        val (d, box) = makeDialog(440, 360, returnOnIdle = false)
        phoneQrDialog = d
        box.addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(12), dp(4))
            addView(TextView(a).apply {
                text = when (focus) {
                    PhoneSetup.Focus.MUSE -> "Muse トークン登録（スマホ）"
                    PhoneSetup.Focus.PC -> "PCの起動設定"
                    PhoneSetup.Focus.HOME -> "ホーム画面を編集"
                    else -> "スマホ設定"
                }
                setTextColor(NativeUi.TEXT_MAIN); setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); typeface = NativeUi.uiBoldFont(a)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(NativeUi.closeButton(a) { d.dismiss() })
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
            if (phoneQrDialog === d) {
                phoneQrDialog = null
                a.echo.phone.cancel()
            }
            a.immersive()
            updateDimmer()
        }
        d.show()
        a.echo.phone.open(focus)
    }

    private fun updatePhoneQr(url: String) {
        val bmp = QrRenderer.render(url, dp(210))
        phoneQrImage?.setImageBitmap(bmp)
        phoneQrHint?.text = "同じ Wi-Fi のスマホで読み取ってください（5分間有効）"
    }

    private fun showPhoneConfirm(summary: String) {
        // Detach the QR dialog's dismiss listener BEFORE dismissing it so Android's async
        // DISMISS message cannot fire phone.cancel() and wipe out the pending proposal.
        phoneQrDialog?.setOnDismissListener(null)
        phoneQrDialog = null
        phoneQrImage = null
        phoneQrHint = null
        val (d, box) = makeDialog(500, 340, returnOnIdle = false)
        var submitted = false
        box.setPadding(dp(18), dp(14), dp(18), dp(14))
        box.addView(TextView(a).apply {
            text = "スマホからの設定変更を確認"
            setTextColor(NativeUi.TEXT_MAIN); setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); typeface = NativeUi.uiBoldFont(a)
        })
        val summaryView = TextView(a).apply {
            text = summary
            setTextColor(NativeUi.TEXT_SUB); setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f); typeface = NativeUi.uiFont(a)
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(dp(2), dp(8), dp(2), dp(8))
        }
        box.addView(ScrollView(a).apply {
            isVerticalScrollBarEnabled = false
            addView(summaryView)
        }, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(6); bottomMargin = dp(10) })
        val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        val cancelBtn = NativeUi.pillButton(a, "やめる", false)
        val saveBtn = NativeUi.pillButton(a, "保存する", true)
        cancelBtn.setOnClickListener { d.dismiss() }
        saveBtn.setOnClickListener {
            if (submitted) return@setOnClickListener
            submitted = true
            saveBtn.isEnabled = false
            cancelBtn.isEnabled = false
            saveBtn.text = "保存中…"
            a.echo.phone.approve()
        }
        row.addView(cancelBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(10) })
        row.addView(saveBtn, LinearLayout.LayoutParams(0, -2, 1f))
        box.addView(row)
        d.setOnDismissListener {
            if (activeDialog === d) activeDialog = null
            if (!submitted) a.echo.phone.cancel()
            a.immersive()
            updateDimmer()
        }
        d.show()
    }

    private fun setReading(value: String) {
        prefs.edit().putString("wakeReading", WakeNames.reading(value)).apply()
        MultiWake.refresh(a)
    }

    private fun showFamilyWake() {
        if (busy || listening || inCall || !a.foreground) return
        speech.stop()
        muse.stopSound()
        val (dialog, box) = makeDialog(720, 356, returnOnIdle = false)
        FamilyWakeDialog(a, voiceLoop, speech, voiceIndex, speakReplies, cuesEnabled).show(dialog, box) {
            if (activeDialog === dialog) activeDialog = null
            a.immersive()
            updateDimmer()
            if (wakeEnabled && !hardwareMuted && a.foreground && !inCall && !busy && !listening) {
                voiceLoop.suppress(700L)
                voiceLoop.startWake()
            }
        }
    }

    private fun showWakeNames() {
        val (d, box) = makeDialog(460)
        box.setPadding(dp(16), dp(16), dp(16), dp(16))
        addGap(box, TextView(a).apply {
            text = "ねぇ、こはく　／　Hey, Muse" + muse.character().takeIf { it.isNotBlank() }?.let { "　／　Hey, " + it }.orEmpty()
            setTextColor(NativeUi.TEXT_MAIN)
            typeface = NativeUi.uiFont(a)
        })
        val field = NativeUi.editField(a, "キャラクター名の読み（任意）", prefs.getString("wakeReading", "").orEmpty())
        field.addTextChangedListener(panelTextWatcher)
        addGap(box, field)
        addGap(box, NativeUi.pillButton(a, "保存", true).apply {
            setOnClickListener {
                try { setReading(field.text.toString()) } catch (_: IllegalArgumentException) {
                    field.error = "32文字以内で読みを入力してください"
                    return@setOnClickListener
                }
                d.dismiss()
            }
        })
        d.show()
    }

    private fun showWakeTuneDialog() {
        voiceLoop.stop()
        val (d, box) = makeDialog(500, 355)
        val graph = NativeUi.TuneGraphView(a).apply { threshold = wakeThreshold }
        val result = TextView(a).apply {
            text = "3秒テスト中に呼びかけてください"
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
                    if (voiceLoop.mode == VoiceLoop.Mode.TUNE) voiceLoop.stop()
                    if (graph.threshold != v) {
                        graph.clear()
                        result.text = "3秒テスト中に呼びかけてください"
                    }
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
            addView(TextView(a).apply { text = "呼びかけ感度テスト"; setTextColor(NativeUi.TEXT_MAIN); setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f); typeface = NativeUi.uiBoldFont(a) }, LinearLayout.LayoutParams(0, -2, 1f))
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
                voiceLoop.startTune(graph.threshold.toDouble())
            }
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6) })
        actions.addView(NativeUi.pillButton(a, "保存", false).apply {
            setOnClickListener { wakeThreshold = seek.progress / 4f - 3f; d.dismiss() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        box.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        d.setOnDismissListener {
            if (activeDialog === d) activeDialog = null
            activeTuneGraph = null; activeTuneResult = null
            if (voiceLoop.mode == VoiceLoop.Mode.TUNE) voiceLoop.stop()
            if (wakeEnabled && !hardwareMuted && a.foreground && !inCall && !busy && !listening) {
                voiceLoop.suppress(700L)
                voiceLoop.startWake()
            }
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
        val btns = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        btns.addView(NativeUi.pillButton(a, "撮り直す", false).apply { setOnClickListener { takeShot() } }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
        sendBtn.setOnClickListener {
            val bytes = capturedBytes ?: return@setOnClickListener
            d.dismiss()
            handleTextTurn("この写真には何が写っている？", fromVoice = false, imageBase64 = Base64.encodeToString(bytes, Base64.NO_WRAP))
        }
        btns.addView(sendBtn, LinearLayout.LayoutParams(0, -2, 1f))
        box.addView(btns, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        d.show()
        takeShot()
    }
}
