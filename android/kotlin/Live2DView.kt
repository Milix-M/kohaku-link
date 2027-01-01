package jp.kohaku.roomlink

import android.content.Context
import android.graphics.*
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.view.Choreographer
import android.view.MotionEvent
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Random
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.*

/**
 * Pure Android Native OpenGL ES 2.0 Live2D + Procedural Twilight Lake view (WebView-free).
 * Reproduces Kohaku's spring motion, blinking, breathing, lip-sync, gaze tracking, and expressions.
 */
internal class Live2DView(context: Context) : GLSurfaceView(context) {
    private val renderer: Renderer

    @Volatile var mouthOpen: Float = 0f
    @Volatile var speakingNow: Boolean = false
    @Volatile var userSpeaking: Boolean = false
    @Volatile var throttleAsr: Boolean = false
    @Volatile var burnInProtection: Boolean = true
    @Volatile var skyPhase: String = "night"
        set(value) {
            if (field != value) {
                field = value
                renderer.requestSceneRebuild()
            }
        }

    // Pace GL work on display ticks. Skip missed ticks instead of rendering a backlog.
    private val clock = Choreographer.getInstance()
    var coveredByVideo = false
        set(value) {
            if (field == value) return
            field = value
            updateFrameClock()
        }
    var coveredByStandby = false
        set(value) {
            if (field == value) return
            field = value
            updateFrameClock()
        }
    private var running = false
    private val shouldRender get() = running && !coveredByVideo && !coveredByStandby
    private var lastRequestNs = 0L
    @Volatile private var motionUntilNs = 0L
    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(now: Long) {
            if (!shouldRender) return
            val fps = when {
                throttleAsr -> 15
                now < motionUntilNs -> 60
                else -> 30
            }
            // Match panels slightly above 60 Hz without slipping to every third refresh.
            if (now - lastRequestNs >= 940_000_000L / fps) {
                lastRequestNs = now
                requestRender()
            }
            clock.postFrameCallback(this)
        }
    }

    // Keep the GL context, but stop display callbacks while either overlay covers the model.
    private fun updateFrameClock() {
        clock.removeFrameCallback(frame)
        if (shouldRender) {
            lastRequestNs = 0L
            clock.postFrameCallback(frame)
        }
    }

    override fun onResume() {
        super.onResume()
        running = true
        updateFrameClock()
    }

    override fun onPause() {
        running = false
        updateFrameClock()
        super.onPause()
    }

    init {
        setEGLContextClientVersion(2)
        // Enable 8-bit stencil buffer for pixel-accurate Live2D eye/mouth clipping masks.
        setEGLConfigChooser(8, 8, 8, 8, 0, 8)
        renderer = Renderer(context, this)
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    fun setLookTarget(x: Float, y: Float) {
        renderer.setLook(x.coerceIn(-1f, 1f), y.coerceIn(-1f, 1f))
    }

    fun playPose(expression: String, gesture: String, weight: Float = 1f, nextGesture: String? = null) {
        motionUntilNs = System.nanoTime() + (if (nextGesture == null) 3_250_000_000L else 5_500_000_000L)
        renderer.playPose(expression, gesture, weight, nextGesture)
    }

    fun stopPose() {
        renderer.stopPose()
    }

    fun performTapAction() {
        motionUntilNs = System.nanoTime() + 2_850_000_000L
        renderer.performTap()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val w = width.coerceAtLeast(1).toFloat()
        val h = height.coerceAtLeast(1).toFloat()
        val nx = ((event.x - w * 0.72f) / (w * 0.35f)).coerceIn(-1f, 1f)
        val ny = ((event.y - h * 0.40f) / (h * 0.45f)).coerceIn(-1f, 1f)
        setLookTarget(nx, ny)
        if (event.action == MotionEvent.ACTION_UP && event.x > w * 0.48f) {
            performTapAction()
        }
        return true
    }

    fun releaseNative() {
        queueEvent { renderer.release() }
    }

    private class Renderer(
        private val context: Context,
        private val host: Live2DView
    ) : GLSurfaceView.Renderer {
        private var nativeHandle: Long = 0L
        private var modelTexId: Int = 0
        private var bgTexId: Int = 0
        private var bgProg: Int = 0
        private var bgPosLoc: Int = -1
        private var bgUvLoc: Int = -1
        private var bgTexLoc: Int = -1
        private var bgOffLoc: Int = -1
        private var bgScaleLoc: Int = -1
        @Volatile private var sceneDirty = true
        private val originNs = System.nanoTime()
        private fun seconds() = (System.nanoTime() - originNs) * 1e-9

        private val quadPos: FloatBuffer = makeFloatBuf(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        private val quadUv: FloatBuffer = makeFloatBuf(floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f))

        // Cached Cubism parameter indices
        private val paramNames = arrayOf(
            "ParamAngleX", "ParamAngleY", "ParamAngleZ",
            "ParamEyeLOpen", "ParamEyeROpen", "ParamEyeLSmile", "ParamEyeRSmile",
            "ParamEyeBallX", "ParamEyeBallY",
            "ParamBrowLY", "ParamBrowRY",
            "ParamMouthOpenY", "ParamMouthForm", "ParamCheek",
            "ParamBodyAngleX", "ParamBodyAngleY", "ParamBodyAngleZ",
            "ParamHairFront", "ParamHairSide", "ParamHairBack", "ParamBreath"
        )
        private val paramIdx = IntArray(paramNames.size) { -1 }
        private val paramVal = FloatArray(paramNames.size)

        // Motion springs & tracks
        private val jointsX = HashMap<String, Float>()
        private val jointsV = HashMap<String, Float>()
        private var lastT = -1.0
        private var ptrX = 0f
        private var ptrY = 0f
        private var ptrAt = -10.0
        private var tapCount = 0
        private val tracks = HashMap<String, Double>()
        private data class PoseAction(
            val expression: String,
            val gesture: String,
            val start: Double,
            val weight: Float,
            var nextGesture: String? = null,
            var changeAt: Double = Double.POSITIVE_INFINITY
        )

        private var curPose: PoseAction? = null
        private var prevPose: PoseAction? = null
        private var prevPoseEnd: Double = -10.0
        private val lock = Any()

        fun requestSceneRebuild() { sceneDirty = true }

        fun setLook(x: Float, y: Float) {
            synchronized(lock) {
                ptrX = x; ptrY = y; ptrAt = seconds()
            }
        }

        fun performTap() {
            val now = seconds()
            synchronized(lock) {
                val names = arrayOf("jump", "wink", "wave")
                val chosen = names[tapCount++ % names.size]
                for (k in names) tracks[k] = -20.0
                tracks[chosen] = now
            }
        }

        fun playPose(expression: String, gesture: String, weight: Float, nextGesture: String?) {
            val now = seconds()
            synchronized(lock) {
                if (curPose != null) {
                    prevPose = curPose
                    prevPoseEnd = now
                }
                val next = nextGesture?.takeIf { it.isNotEmpty() && it != "none" }
                val delay = if (gesture in setOf("nod", "wink", "wink_right", "recoil", "shake")) 1.45 else 2.25
                curPose = PoseAction(
                    expression = expression,
                    gesture = gesture,
                    start = now,
                    weight = weight.coerceIn(0.3f, 1f),
                    nextGesture = next,
                    changeAt = if (next != null) now + delay else Double.POSITIVE_INFINITY
                )
            }
        }

        fun stopPose() {
            val now = seconds()
            synchronized(lock) {
                if (curPose != null) {
                    prevPose = curPose
                    prevPoseEnd = now
                }
                curPose = null
            }
        }

        fun release() {
            if (nativeHandle != 0L) {
                Live2DNative.destroy(nativeHandle)
                nativeHandle = 0L
            }
            if (modelTexId != 0) { GLES20.glDeleteTextures(1, intArrayOf(modelTexId), 0); modelTexId = 0 }
            if (bgTexId != 0) { GLES20.glDeleteTextures(1, intArrayOf(bgTexId), 0); bgTexId = 0 }
            if (bgProg != 0) { GLES20.glDeleteProgram(bgProg); bgProg = 0 }
        }

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            GLES20.glClearColor(0.08f, 0.09f, 0.21f, 1f)
            bgProg = createBgProgram()
            bgPosLoc = GLES20.glGetAttribLocation(bgProg, "aPos")
            bgUvLoc = GLES20.glGetAttribLocation(bgProg, "aUv")
            bgTexLoc = GLES20.glGetUniformLocation(bgProg, "uTex")
            bgOffLoc = GLES20.glGetUniformLocation(bgProg, "uBgOffset")
            bgScaleLoc = GLES20.glGetUniformLocation(bgProg, "uBgScale")
            bgTexId = genTexture()
            sceneDirty = true

            if (Live2DNative.isAvailable()) {
                if (nativeHandle != 0L) Live2DNative.destroy(nativeHandle)
                nativeHandle = Live2DNative.create(context.assets, "live2d/kohaku.moc3")
                if (nativeHandle != 0L) {
                    modelTexId = loadLive2DTexture()
                    Live2DNative.initGl(nativeHandle, modelTexId, 960, 480)
                    for (i in paramNames.indices) {
                        paramIdx[i] = Live2DNative.findParam(nativeHandle, paramNames[i])
                    }
                }
            }
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            GLES20.glViewport(0, 0, width, height)
            if (nativeHandle != 0L) Live2DNative.resize(nativeHandle, width, height)
        }

        override fun onDrawFrame(gl: GL10?) {
            if (sceneDirty) {
                sceneDirty = false
                uploadLakeBackground(host.skyPhase)
            }

            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_STENCIL_BUFFER_BIT)
            val t = seconds()
            drawBackground(t)

            if (nativeHandle != 0L) {
                val transform = stepMotion(t)
                Live2DNative.applyParams(nativeHandle, paramIdx, paramVal)
                // Default composition: right side of 960x480 screen (matching Echo Kohaku layout)
                Live2DNative.render(
                    nativeHandle,
                    transform[0],
                    transform[1],
                    transform[2]
                )
            }
        }

        private fun sat(x: Float) = x.coerceIn(0f, 1f)
        private fun ease(x: Float): Float { val s = sat(x); return s * s * (3f - 2f * s) }
        private fun range(a: Float, b: Float, x: Float) = ease((x - a) / (b - a))

        private fun spring(name: String, target: Float, dt: Float, w: Float = 12f, d: Float = 0.8f): Float {
            var x0 = jointsX[name] ?: 0f
            var v0 = jointsV[name] ?: 0f
            val f = w * sqrt(1f - d * d)
            val k = exp(-w * d * dt)
            val c = cos(f * dt)
            val b = sin(f * dt) / f
            val dx = x0 - target
            x0 = target + k * (dx * c + (v0 + w * d * dx) * b)
            v0 = k * (v0 * c - (w * d * v0 + w * w * dx) * b)
            jointsX[name] = x0
            jointsV[name] = v0
            return x0
        }

        private class PoseState(
            var angleX: Float, var angleY: Float, var angleZ: Float,
            var eyeLOpen: Float, var eyeROpen: Float, var eyeLSmile: Float, var eyeRSmile: Float,
            var eyeBallX: Float, var eyeBallY: Float,
            var browLY: Float, var browRY: Float,
            var mouthForm: Float, var cheek: Float,
            var bodyX: Float, var bodyY: Float, var bodyZ: Float,
            var hairFront: Float, var hairSide: Float, var hairBack: Float,
            var extraX: Float, var extraY: Float, var zoom: Float
        )

        private val eyeGestures = setOf("wink", "wink_right", "left", "right", "up", "down", "scan", "double_take")

        private fun applyPoseAction(s: PoseState, action: PoseAction, t: Double, fade: Float) {
            val a = (t - action.start).toFloat()
            if (a < 0f || a > 3.25f) return
            fun env(start: Float, rise: Float, hold: Float, end: Float) =
                range(start, rise, a) * range(end, hold, a) * fade
            val w = env(0f, 0.32f, 2.21f, 3.18f)
            fun blend(cur: Float, target: Float, amt: Float = w) = cur + amt * (target - cur)
            fun eyes(x: Float, y: Float, f: Float = w) {
                s.eyeBallX = blend(s.eyeBallX, x, f)
                s.eyeBallY = blend(s.eyeBallY, y, f)
            }
            fun smileEyes(f: Float) {
                s.eyeLSmile = blend(s.eyeLSmile, 1f, f)
                s.eyeRSmile = blend(s.eyeRSmile, 1f, f)
            }
            fun closeEyes(f: Float) {
                s.eyeLOpen *= 1f - f
                s.eyeROpen *= 1f - f
            }
            fun brows(left: Float, right: Float = left, f: Float = w) {
                s.browLY = blend(s.browLY, left, f)
                s.browRY = blend(s.browRY, right, f)
            }
            fun turn(x: Float, y: Float, z: Float, f: Float = w) {
                s.angleX = blend(s.angleX, x + 0.16f * s.angleX, f)
                s.angleY = blend(s.angleY, y + 0.16f * s.angleY, f)
                s.angleZ = blend(s.angleZ, z + 0.16f * s.angleZ, f)
                s.bodyX = blend(s.bodyX, x * 0.28f, f)
                s.bodyY = blend(s.bodyY, y * 0.28f, f)
                s.bodyZ = blend(s.bodyZ, z * 0.35f, f)
            }
            val pxToGl = 0.0014f

            when (action.expression) {
                "smile" -> {
                    s.mouthForm = blend(s.mouthForm, 1f)
                    smileEyes(w); brows(0.37f); s.cheek = blend(s.cheek, 0.6f)
                    if (action.gesture !in eyeGestures) {
                        closeEyes(env(0.15f, 0.38f, 0.83f, 1.18f))
                    }
                }
                "shy" -> {
                    s.cheek = blend(s.cheek, 1f); s.mouthForm = blend(s.mouthForm, 0.72f)
                    brows(-0.24f, -0.13f); eyes(-0.56f, -0.49f, env(0.1f, 0.27f, 1.12f, 1.81f))
                    turn(-9f, -11f, -9f); closeEyes(0.23f * w)
                }
                "surprised" -> {
                    brows(0.98f); s.mouthForm = blend(s.mouthForm, -0.36f)
                    turn(0f, 13f, 3f, env(0f, 0.16f, 0.54f, 1.19f))
                    s.extraY += env(0f, 0.15f, 0.19f, 0.64f) * 27f * pxToGl
                }
                "worried" -> {
                    brows(-0.62f, -0.47f); s.mouthForm = blend(s.mouthForm, -0.82f)
                    closeEyes(0.17f * w); turn(4f, -9f, 8f)
                }
                "proud" -> {
                    brows(0.56f, -0.15f); turn(-11f, 14f, -8f)
                    s.mouthForm = blend(s.mouthForm, 0.92f); closeEyes(0.31f * w)
                    eyes(0.3f, -0.32f); s.cheek = blend(s.cheek, 0.36f)
                }
                "pout" -> {
                    brows(-0.72f, -0.66f); turn(-6f, -6f, 6f)
                    s.mouthForm = blend(s.mouthForm, -0.98f); s.cheek = blend(s.cheek, 0.86f)
                    closeEyes(0.17f * w); eyes(0.36f, 0.2f)
                }
                "sleepy" -> {
                    brows(-0.44f, -0.49f); closeEyes(0.58f * w)
                    s.mouthForm = blend(s.mouthForm, 0.08f); eyes(-0.23f, -0.34f); turn(-3f, -10f, -7f)
                }
                "thinking" -> {
                    brows(0.62f, -0.26f); eyes(0.68f, 0.67f, env(0.04f, 0.26f, 1.38f, 2.05f))
                    turn(10f, 9f, 13f); s.mouthForm = blend(s.mouthForm, -0.2f)
                }
            }

            val u = env(0f, 0.26f, 1.44f, 2.11f)
            when (action.gesture) {
                "nod" -> {
                    val dip = env(0.01f, 0.29f, 0.32f, 0.58f) + 0.72f * env(0.51f, 0.77f, 0.81f, 1.14f)
                    s.angleY -= 21f * dip; s.bodyY -= 3.7f * dip; s.extraY -= 21f * dip * pxToGl
                }
                "shake" -> {
                    val shift = sin(2f * PI.toFloat() * (a - 0.04f) / 0.78f) * env(0f, 0.17f, 1.17f, 1.65f)
                    s.angleX += 24f * shift; s.bodyX += 4f * shift; s.hairFront -= 0.3f * shift
                }
                "tilt" -> turn(-7f, 3f, -23f, env(0f, 0.49f, 1.38f, 2.33f))
                "left", "right" -> {
                    val side = if (action.gesture == "left") -1f else 1f
                    eyes(0.91f * side, 0f, env(0f, 0.15f, 1.39f, 1.7f))
                    turn(25f * side, 2f, 4f * side, env(0.05f, 0.47f, 1.51f, 2.16f))
                    s.extraX += 33f * side * u * pxToGl
                }
                "bow" -> {
                    val b = env(0.02f, 0.58f, 1.11f, 1.94f)
                    closeEyes(env(0.11f, 0.42f, 1.12f, 1.55f)); smileEyes(b); turn(0f, -29f, 0f, b)
                    s.extraY -= 78f * b * pxToGl; s.hairFront += 0.38f * b
                }
                "wink", "wink_right" -> {
                    val k = env(0.12f, 0.34f, 1.03f, 1.37f)
                    val d = if (action.gesture == "wink") 1f else -1f
                    if (d > 0f) {
                        s.eyeLOpen *= 1f - k; s.eyeROpen = blend(s.eyeROpen, 0.98f, k)
                        s.eyeLSmile = blend(s.eyeLSmile, 1f, k); s.browLY = blend(s.browLY, 0.54f, u)
                    } else {
                        s.eyeROpen *= 1f - k; s.eyeLOpen = blend(s.eyeLOpen, 0.98f, k)
                        s.eyeRSmile = blend(s.eyeRSmile, 1f, k); s.browRY = blend(s.browRY, 0.54f, u)
                    }
                    s.cheek = blend(s.cheek, 0.96f, u)
                    turn(-8f * d, 4f, -15f * d, u); s.extraX -= 28f * d * u * pxToGl
                }
                "jump" -> {
                    fun hop(from: Float, to: Float): Float { val p = sat((a - from) / (to - from)); return p * (1f - p) * 4f }
                    val lift = hop(0.19f, 0.80f) + 0.61f * hop(0.94f, 1.42f)
                    val land = env(0f, 0.14f, 0.19f, 0.30f) + env(0.69f, 0.82f, 0.9f, 1.03f) + 0.62f * env(1.32f, 1.44f, 1.49f, 1.79f)
                    s.extraY += (87f * lift - 32f * land) * pxToGl
                    s.angleY += 13f * lift - 9f * land; s.bodyY -= 6f * land
                    s.hairBack += 0.7f * (land - lift); s.hairSide += 0.65f * (lift - land)
                }
                "giggle" -> {
                    val laugh = env(0.06f, 0.28f, 1.41f, 1.95f)
                    val c = 0.5f - 0.5f * cos(15f * a)
                    val bounce = c * c * laugh
                    closeEyes(laugh); smileEyes(laugh); s.mouthForm = blend(s.mouthForm, 1f, laugh); s.cheek = blend(s.cheek, 0.84f, laugh)
                    turn(7f, -12f + 7f * bounce, 11f, laugh)
                    s.extraY += (23f * bounce - 19f * laugh) * pxToGl
                    s.bodyY += 4f * bounce; s.hairFront += 0.43f * bounce
                }
                "sway" -> {
                    val f = env(0f, 0.38f, 2.29f, 2.95f)
                    val lead = sin(5f * a); val trail = sin(5f * a - 0.54f)
                    turn(9f * lead, 3f * cos(10f * a), -19f * lead, f)
                    s.extraX += 88f * trail * f * pxToGl; s.extraY -= 17f * cos(10f * a - 0.66f) * f * pxToGl
                    s.bodyZ += 4f * f * (lead - trail); s.hairSide -= 0.69f * f * cos(5f * a - 0.54f)
                }
                "bounce" -> {
                    val b = env(0f, 0.13f, 1.61f, 2.12f) * (1f - a * 0.27f)
                    val beat = sin(10f * a) * b
                    s.extraY -= 42f * beat * pxToGl
                    s.bodyY -= 7f * beat; s.angleY -= 17f * sin(10f * a - 0.55f) * b
                    s.angleZ += 8f * sin(5f * a) * b; s.hairBack += 0.62f * cos(10f * a) * b
                }
                "cheer" -> {
                    val wind = env(0f, 0.27f, 0.31f, 0.55f)
                    val up = env(0.29f, 0.52f, 1.11f, 1.83f)
                    turn(9f * wind - 13f * up, 21f * up - 19f * wind, 21f * up - 9f * wind, maxOf(wind, up))
                    s.extraY += (43f * up - 48f * wind) * pxToGl; s.extraX += (59f * up - 18f * wind) * pxToGl
                    s.bodyZ += 3f * up; s.hairFront -= 0.6f * env(0.3f, 0.45f, 0.51f, 0.94f)
                    brows(0.92f, 0.72f, up)
                }
                "lean" -> {
                    val approach = env(0.04f, 0.65f, 1.67f, 2.55f)
                    s.zoom += 0.145f * approach
                    eyes(0f, -0.05f, u); turn(-6f, -6f, 9f, env(0.14f, 0.78f, 1.43f, 2.46f))
                    s.extraX -= 35f * approach * pxToGl; s.extraY -= 18f * env(0.64f, 1.06f, 1.22f, 1.77f) * pxToGl
                    s.hairSide += 0.38f * env(0.12f, 0.54f, 0.69f, 1.28f)
                }
                "listen" -> {
                    val f = env(0f, 0.46f, 1.52f, 2.24f)
                    s.zoom += 0.064f * f
                    turn(13f, -4f, 19f, f); eyes(-0.29f, 0.18f, f)
                    s.extraX += 72f * f * pxToGl; s.bodyX += 3f * f; s.browRY = blend(s.browRY, 0.69f, f)
                    s.angleY -= 7f * env(0.79f, 1.06f, 1.1f, 1.35f)
                }
                "recoil" -> {
                    val shock = env(0f, 0.15f, 0.32f, 0.75f)
                    val recover = env(0.44f, 0.78f, 0.85f, 1.49f)
                    s.zoom -= 0.09f * shock
                    s.extraX += (39f * shock - 14f * recover) * pxToGl; s.extraY += (34f * shock + 14f * recover) * pxToGl
                    s.angleY += 22f * shock - 10f * recover; s.bodyY += 7f * shock - 4f * recover
                    s.angleZ -= 13f * shock + 6f * recover; s.hairFront -= 0.62f * env(0.05f, 0.26f, 0.33f, 0.74f)
                    eyes(0f, 0f, u); closeEyes(env(0.58f, 0.64f, 0.69f, 0.8f))
                }
                "double_take" -> {
                    val glance = env(0.03f, 0.19f, 0.38f, 0.67f) + env(0.75f, 0.9f, 1.64f, 2.13f)
                    val turnHead = env(0.09f, 0.33f, 0.42f, 0.7f) + env(0.8f, 1.05f, 1.72f, 2.42f)
                    val second = env(0.77f, 0.94f, 1.52f, 2.13f)
                    eyes(0.93f, 0.11f, glance); turn(24f, 5f, 10f, turnHead)
                    brows(0.97f, 0.91f, second)
                    s.extraX += 49f * turnHead * pxToGl; s.extraY += 18f * second * pxToGl; s.zoom += 0.06f * second
                }
                "sulk" -> {
                    val f = env(0.1f, 0.43f, 1.72f, 2.36f)
                    eyes(-0.94f, 0.32f, env(0f, 0.22f, 1.37f, 1.71f)); turn(-27f, 7f, 12f, f)
                    s.extraX -= 67f * f * pxToGl; s.bodyX -= 2f * f
                    closeEyes(env(0.14f, 0.27f, 0.8f, 1.07f)); s.mouthForm = blend(s.mouthForm, -0.79f, f)
                }
                "doze" -> {
                    val drop = env(0.03f, 1.27f, 1.49f, 1.74f)
                    val startle = env(1.51f, 1.77f, 1.83f, 2.21f)
                    closeEyes(env(0f, 0.81f, 1.5f, 1.64f)); turn(6f, -27f, 17f, drop)
                    s.angleY += 17f * startle; s.bodyY += 5f * startle
                    s.extraY -= (71f * drop - 24f * startle) * pxToGl; s.extraX += 31f * drop * pxToGl
                    s.hairFront += 0.53f * drop - 0.48f * startle
                    brows(0.89f, 0.89f, startle)
                }
                "up", "down" -> {
                    val d = if (action.gesture == "up") 1f else -1f
                    eyes(0.14f, 0.86f * d, env(0.01f, 0.19f, 1.24f, 1.68f))
                    turn(5f, 24f * d, 3f, env(0.12f, 0.56f, 1.38f, 2.07f))
                    s.extraY += 22f * d * u * pxToGl; s.hairFront -= 0.31f * d * u
                }
                "scan" -> {
                    val l = env(0.03f, 0.17f, 0.71f, 1.05f); val r = env(0.71f, 0.95f, 1.69f, 1.96f)
                    eyes(0.95f * (r - l), 0.09f, env(0f, 0.11f, 1.95f, 2.22f))
                    val side = env(0.86f, 1.26f, 1.74f, 2.27f) - env(0.1f, 0.49f, 0.79f, 1.23f)
                    s.angleX += 20f * side; s.bodyX += 4f * side; s.extraX += 46f * side * pxToGl
                }
                "peek" -> {
                    val hide = env(0f, 0.48f, 0.61f, 0.93f)
                    val appear = env(0.38f, 0.91f, 1.67f, 2.52f)
                    s.extraX -= 46f * hide * pxToGl; s.extraY -= (42f * hide - 18f * appear) * pxToGl
                    turn(-14f * hide + 12f * appear, -10f * hide + 6f * appear, -12f * hide + 15f * appear, maxOf(hide, appear))
                    eyes(0.45f * appear, 0.1f * appear, appear)
                }
            }
        }

        private fun stepMotion(t: Double): FloatArray {
            val dt = if (lastT < 0) 1f / 30f else (t - lastT).toFloat().coerceIn(0.001f, 0.05f)
            lastT = t
            val tf = t.toFloat()

            val px: Float; val py: Float; val pAge: Float
            val waveP: Float; val winkP: Float; val jumpP: Float
            var activePose: PoseAction?
            var fadingPose: PoseAction?
            var fadingAge: Float
            synchronized(lock) {
                px = ptrX; py = ptrY; pAge = (t - ptrAt).toFloat()
                waveP = sat(((t - (tracks["wave"] ?: -20.0)) / 2.85).toFloat())
                winkP = sat(((t - (tracks["wink"] ?: -20.0)) / 2.35).toFloat())
                jumpP = sat(((t - (tracks["jump"] ?: -20.0)) / 2.18).toFloat())
                val cur = curPose
                if (cur != null && cur.nextGesture != null && t >= cur.changeAt) {
                    val nextG = cur.nextGesture!!
                    prevPose = cur
                    prevPoseEnd = t
                    curPose = PoseAction(cur.expression, nextG, t, cur.weight)
                } else if (cur != null && t - cur.start > 3.25) {
                    curPose = null
                }
                if (prevPose != null && t - prevPoseEnd > 0.25) {
                    prevPose = null
                }
                activePose = curPose
                fadingPose = prevPose
                fadingAge = (t - prevPoseEnd).toFloat()
            }

            val w = spring("wave", range(0f, 0.17f, waveP) * range(1f, 0.78f, waveP), dt, 22f, 0.87f)
            val k = spring("wink", range(0f, 0.17f, winkP) * range(1f, 0.78f, winkP), dt, 22f, 0.87f)
            val j = spring("jump", range(0f, 0.17f, jumpP) * range(1f, 0.78f, jumpP), dt, 22f, 0.87f)
            fun hop(a: Float, b: Float): Float { val r = sat((jumpP - a) / (b - a)); return 4f * r * (1f - r) }
            val lift = spring("height", j * (54f - 148f * hop(0.14f, 0.48f) - 117f * hop(0.50f, 0.82f)), dt, 28f, 0.71f)
            val focus = spring("focus", if (host.userSpeaking) 1f else 0f, dt)
            val talk = spring("talk", if (host.speakingNow) 1f else 0f, dt, 22f)
            val tracking = range(5f, 2.2f, pAge)
            val ex = spring("eyeX", px * tracking + 0.13f * sin(1.62f * tf), dt, 30f)
            val ey = spring("eyeY", py * tracking + 0.09f * cos(1.8f * tf), dt, 28f)
            val yaw = spring("yaw", ex * 0.23f + 0.065f * sin(1.52f * tf) + 0.13f * w - 0.105f * k, dt, 8f)
            val pitch = spring("pitch", ey * 0.13f + 0.04f * sin(tf * 2.3f) + 0.025f * talk * sin(tf * 9f) + lift * 0.00075f, dt, 13f)
            val roll = spring("roll", 0.053f * sin(tf * 1.86f) + 0.025f * sin(tf * 0.89f) + 0.084f * ex + 0.15f * w - 0.138f * k + 0.094f * focus + 0.06f * j * sin(4f * PI.toFloat() * jumpP), dt, 9f, 0.69f)
            val breath = sin(2.36f * tf) + 0.22f * sin(4.72f * tf - 0.8f)
            val sway = spring("sway", 18f * sin(tf * 1.44f) + 24f * ex + 54f * w - 53f * k + 10f * talk * sin(tf * 6f), dt, 7f)
            val hair = spring("hair", -(jointsV["roll"] ?: 0f) * 70f - (jointsV["sway"] ?: 0f) * 0.24f + 10f * sin(tf * 2.2f), dt, 8f, 0.46f)
            val flutter = spring("flutter", -(jointsV["height"] ?: 0f) * 0.115f + 13f * breath, dt, 9f, 0.45f)
            val ribbon = spring("ribbon", hair * 0.6f + flutter * 0.42f + 7f * sin(3.2f * tf), dt, 11f, 0.42f)
            val blinkAt = (t % 4.61).toFloat()
            val blink = maxOf(
                range(0f, 0.095f, blinkAt) * range(0.265f, 0.115f, blinkAt),
                range(3f, 3.08f, (t % 8.2).toFloat()) * range(3.24f, 3.1f, (t % 8.2).toFloat())
            )
            val joy = range(0.32f, 0.93f, j)
            val wink = range(0.13f, 0.29f, winkP) * range(0.83f, 0.68f, winkP)
            val bow = w * range(0.11f, 0.34f, waveP) * range(0.68f, 0.39f, waveP)

            val st = PoseState(
                angleX = 105f * yaw - 10f * w,
                angleY = -120f * pitch - 25f * bow,
                angleZ = 87f * roll - 8f * w,
                eyeLOpen = 1f - maxOf(blink, joy, wink, bow),
                eyeROpen = 1f - maxOf(blink, joy, bow),
                eyeLSmile = maxOf(joy, wink, bow),
                eyeRSmile = maxOf(joy, bow),
                eyeBallX = ex,
                eyeBallY = -ey,
                browLY = 0.48f * k + 0.3f * focus,
                browRY = 0.52f * j + 0.3f * focus,
                mouthForm = 0.24f + 0.76f * maxOf(j, w, k),
                cheek = 0.85f * k + 0.5f * j,
                bodyX = sway / 9f,
                bodyY = -9f * bow - 1.8f * breath,
                bodyZ = 25f * roll,
                hairFront = hair / 75f,
                hairSide = ribbon / 65f,
                hairBack = hair / 100f + flutter / 170f,
                extraX = sway * 0.0005f,
                extraY = (-lift * 0.0011f - bow * 0.10f - breath * 0.008f),
                zoom = 0f
            )

            // Cross-fade previous pose out and apply AI-driven pose in
            if (fadingPose != null && fadingAge in 0f..0.24f) {
                val outFade = (1f - ease(fadingAge / 0.24f)) * fadingPose.weight
                applyPoseAction(st, fadingPose, t, outFade)
            }
            if (activePose != null) {
                applyPoseAction(st, activePose, t, activePose.weight)
            }

            // Mouth aperture strictly follows real audio RMS during speech
            val mouthY = if (host.speakingNow || host.mouthOpen > 0.02f) {
                spring("mouth", host.mouthOpen, dt, 42f, 0.85f)
            } else {
                spring("mouth", maxOf(0.5f * w, 0.7f * j, 0.3f * k), dt, 35f, 0.85f)
            }

            paramVal[0] = st.angleX; paramVal[1] = st.angleY; paramVal[2] = st.angleZ
            paramVal[3] = st.eyeLOpen; paramVal[4] = st.eyeROpen; paramVal[5] = st.eyeLSmile; paramVal[6] = st.eyeRSmile
            paramVal[7] = st.eyeBallX; paramVal[8] = st.eyeBallY
            paramVal[9] = st.browLY; paramVal[10] = st.browRY
            paramVal[11] = mouthY; paramVal[12] = st.mouthForm; paramVal[13] = st.cheek
            paramVal[14] = st.bodyX; paramVal[15] = st.bodyY; paramVal[16] = st.bodyZ
            paramVal[17] = st.hairFront; paramVal[18] = st.hairSide; paramVal[19] = st.hairBack
            paramVal[20] = 0.5f + 0.4f * breath

            // Slow Lissajous pixel-shift to prevent OLED/LCD burn-in during 24/7 kiosk operation
            val burnX = if (host.burnInProtection) (sin(t * 0.011 + 0.4) * 0.032).toFloat() else 0f
            val burnY = if (host.burnInProtection) (cos(t * 0.0083 + 0.2) * 0.022).toFloat() else 0f

            // Exact bust-up framing matching original Echo Kohaku layout
            val scale = 4.12f * (1f + st.zoom)
            val offsetX = 0.47f + st.extraX + burnX
            val offsetY = -1.83f + st.extraY + burnY
            return floatArrayOf(scale, offsetX, offsetY)
        }

        private fun genTexture(): Int {
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            return ids[0]
        }

        private fun loadLive2DTexture(): Int {
            val opts = BitmapFactory.Options().apply {
                inPremultiplied = true
                inSampleSize = 1
            }
            val bmp = context.assets.open("live2d/texture_00.png").use { BitmapFactory.decodeStream(it, null, opts) }
                ?: return 0
            val tex = genTexture()
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR_MIPMAP_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
            GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D)
            bmp.recycle()
            return tex
        }

        private fun uploadLakeBackground(phase: String) {
            val w = 640; val h = 320
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            val night = phase == "night"
            val day = phase == "day"

            // Sky gradient
            val sky = when {
                night -> intArrayOf(0xFF0D1737.toInt(), 0xFF243261.toInt(), 0xFF675991.toInt(), 0xFFC892AC.toInt())
                day -> intArrayOf(0xFF1B5993.toInt(), 0xFF498DC2.toInt(), 0xFFABCDE1.toInt(), 0xFFFFEBCD.toInt())
                else -> intArrayOf(0xFF222552.toInt(), 0xFF624E94.toInt(), 0xFFEE93AD.toInt(), 0xFFFFDFAA.toInt())
            }
            p.shader = LinearGradient(0f, 0f, 0f, h * 0.72f, sky, null, Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
            p.shader = null

            // Stars
            val rng = Random(32101L)
            val starCount = if (night) 320 else if (day) 0 else 80
            p.color = 0xFFFFFAF1.toInt()
            for (i in 0 until starCount) {
                val sx = rng.nextFloat() * w
                val sy = rng.nextFloat() * h * 0.62f
                val r = 0.5f + rng.nextFloat() * 1.4f
                p.alpha = ((1f - sy / (h * 0.68f)) * (80 + rng.nextInt(175))).toInt().coerceIn(20, 255)
                c.drawCircle(sx, sy, r, p)
            }
            p.alpha = 255

            // Moon / Sun glow
            val cx = w * 0.49f
            val cy = if (night) h * 0.19f else if (day) h * 0.27f else h * 0.52f
            val glowColor = if (night) 0x809FB5FF.toInt() else 0xB8FFF2B5.toInt()
            p.shader = RadialGradient(cx, cy, if (night) 70f else 110f, glowColor, 0x00FFFFFF, Shader.TileMode.CLAMP)
            c.drawCircle(cx, cy, if (night) 70f else 110f, p)
            p.shader = null
            p.color = 0xFFFFFBDC.toInt()
            c.drawCircle(cx, cy, if (night) 16f else 18f, p)
            if (night) {
                p.color = 0xFF2B3B6E.toInt()
                c.drawCircle(cx - 5.5f, cy - 4.5f, 15.5f, p)
            }

            // Mountain ridges
            val shore = h * 0.73f
            val ridgeColors = if (night) intArrayOf(0xFF4B4774.toInt(), 0xFF333560.toInt(), 0xFF21264B.toInt())
            else if (day) intArrayOf(0xFF8BB0C0.toInt(), 0xFF6082A6.toInt(), 0xFF426288.toInt())
            else intArrayOf(0xFFB57B96.toInt(), 0xFF7D5D88.toInt(), 0xFF463E6B.toInt())
            for (layer in 0..2) {
                val path = Path()
                path.moveTo(0f, shore)
                for (x in 0..w step 4) {
                    val xf = x.toFloat() / w
                    val arch = abs(xf - 0.46f)
                    val ridge = shore - (38f - layer * 10f) - 22f * arch -
                        14f * sin(xf * 11f + layer * 2.1f) - 7f * cos(xf * 27f + layer * 4f)
                    path.lineTo(x.toFloat(), ridge)
                }
                path.lineTo(w.toFloat(), shore)
                path.close()
                p.color = ridgeColors[layer]
                c.drawPath(path, p)
            }

            // Lake reflection
            val lakeColors = if (night) intArrayOf(0xFF4E5080.toInt(), 0xFF182245.toInt())
            else if (day) intArrayOf(0xFF9AC5DD.toInt(), 0xFF325375.toInt())
            else intArrayOf(0xFFC28AA6.toInt(), 0xFF4B3D74.toInt())
            p.shader = LinearGradient(0f, shore, 0f, h.toFloat(), lakeColors, null, Shader.TileMode.CLAMP)
            c.drawRect(0f, shore, w.toFloat(), h.toFloat(), p)
            p.shader = null

            // Shimmer lines on water
            p.color = if (night) 0x55D4DAFA else 0x77FFF4CA
            for (i in 0 until 90) {
                val z = rng.nextFloat()
                val sx = cx + (rng.nextFloat() - 0.5f) * (34f + z * 110f)
                val sy = shore + z * (h - shore)
                c.drawRect(sx - 8f * (1f + z), sy, sx + 8f * (1f + z), sy + 1.4f, p)
            }
            // Distant shore lights
            p.color = 0x99FFBE6B.toInt()
            for (i in 0 until 45) {
                val lx = rng.nextFloat() * w
                val ly = shore - 1f - rng.nextFloat() * 4f
                c.drawCircle(lx, ly, 1.2f, p)
            }

            // Left contrast shade for clock/weather readability
            p.shader = LinearGradient(0f, 0f, w * 0.65f, 0f, 0x880D1739.toInt(), 0x000D1739, Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
            p.shader = null

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bgTexId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
            bmp.recycle()
        }

        private fun drawBackground(t: Double) {
            GLES20.glDisable(GLES20.GL_BLEND)
            GLES20.glDisable(GLES20.GL_STENCIL_TEST)
            GLES20.glUseProgram(bgProg)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bgTexId)
            GLES20.glUniform1i(bgTexLoc, 0)
            if (host.burnInProtection) {
                val ox = (sin(t * 0.011) * 0.016).toFloat()
                val oy = (cos(t * 0.0083) * 0.016).toFloat()
                GLES20.glUniform2f(bgOffLoc, ox, oy)
                GLES20.glUniform1f(bgScaleLoc, 0.96f)
            } else {
                GLES20.glUniform2f(bgOffLoc, 0f, 0f)
                GLES20.glUniform1f(bgScaleLoc, 1f)
            }
            GLES20.glEnableVertexAttribArray(bgPosLoc)
            GLES20.glEnableVertexAttribArray(bgUvLoc)
            GLES20.glVertexAttribPointer(bgPosLoc, 2, GLES20.GL_FLOAT, false, 0, quadPos)
            GLES20.glVertexAttribPointer(bgUvLoc, 2, GLES20.GL_FLOAT, false, 0, quadUv)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(bgPosLoc)
            GLES20.glDisableVertexAttribArray(bgUvLoc)
        }

        private fun createBgProgram(): Int {
            val vs = """
                attribute vec2 aPos;
                attribute vec2 aUv;
                uniform vec2 uBgOffset;
                uniform float uBgScale;
                varying vec2 vUv;
                void main() {
                    vUv = (aUv - vec2(0.5)) * uBgScale + vec2(0.5) + uBgOffset;
                    gl_Position = vec4(aPos, 0.0, 1.0);
                }
            """.trimIndent()
            val fs = """
                precision mediump float;
                varying vec2 vUv;
                uniform sampler2D uTex;
                void main() { gl_FragColor = texture2D(uTex, vUv); }
            """.trimIndent()
            fun sh(t: Int, s: String): Int {
                val id = GLES20.glCreateShader(t)
                GLES20.glShaderSource(id, s)
                GLES20.glCompileShader(id)
                return id
            }
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, sh(GLES20.GL_VERTEX_SHADER, vs))
            GLES20.glAttachShader(p, sh(GLES20.GL_FRAGMENT_SHADER, fs))
            GLES20.glLinkProgram(p)
            return p
        }

        private fun makeFloatBuf(arr: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(arr.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(arr); position(0)
            }
    }
}
