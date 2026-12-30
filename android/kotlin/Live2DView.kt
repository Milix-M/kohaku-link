package jp.kohaku.roomlink

import android.content.Context
import android.graphics.*
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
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
    @Volatile var busyFps: Boolean = false
    @Volatile var throttleAsr: Boolean = false
    @Volatile var skyPhase: String = "night"
        set(value) {
            if (field != value) {
                field = value
                renderer.requestSceneRebuild()
            }
        }

    init {
        setEGLContextClientVersion(2)
        // Enable 8-bit stencil buffer for pixel-accurate Live2D eye/mouth clipping masks.
        setEGLConfigChooser(8, 8, 8, 8, 0, 8)
        renderer = Renderer(context, this)
        setRenderer(renderer)
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    fun setLookTarget(x: Float, y: Float) {
        renderer.setLook(x.coerceIn(-1f, 1f), y.coerceIn(-1f, 1f))
    }

    fun playPose(expression: String, gesture: String, weight: Float = 1f) {
        renderer.playPose(expression, gesture, weight)
    }

    fun stopPose() {
        renderer.stopPose()
    }

    fun performTapAction() {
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
        @Volatile private var sceneDirty = true
        private var lastFrameNs = 0L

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
        private var curPoseExp = ""
        private var curPoseGes = ""
        private var curPoseStart = -10.0
        private var curPoseWeight = 1f
        private val lock = Any()

        fun requestSceneRebuild() { sceneDirty = true }

        fun setLook(x: Float, y: Float) {
            synchronized(lock) {
                ptrX = x; ptrY = y; ptrAt = System.nanoTime() * 1e-9
            }
        }

        fun performTap() {
            val now = System.nanoTime() * 1e-9
            synchronized(lock) {
                val names = arrayOf("jump", "wink", "wave")
                val chosen = names[tapCount++ % names.size]
                for (k in names) tracks[k] = -20.0
                tracks[chosen] = now
            }
        }

        fun playPose(expression: String, gesture: String, weight: Float) {
            val now = System.nanoTime() * 1e-9
            synchronized(lock) {
                curPoseExp = expression
                curPoseGes = gesture
                curPoseStart = now
                curPoseWeight = weight
            }
        }

        fun stopPose() {
            synchronized(lock) {
                curPoseExp = ""
                curPoseGes = ""
                curPoseStart = -10.0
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
            // Adaptive FPS cap to keep CPU & battery cool on Echo Show 5
            val targetFps = when {
                host.throttleAsr -> 6
                host.busyFps || host.speakingNow -> 30
                else -> 16
            }
            val nowNs = System.nanoTime()
            val minStepNs = 1_000_000_000L / targetFps
            val elapsed = nowNs - lastFrameNs
            if (lastFrameNs != 0L && elapsed < minStepNs) {
                val sleepMs = (minStepNs - elapsed) / 1_000_000L
                if (sleepMs > 1) try { Thread.sleep(sleepMs) } catch (_: InterruptedException) {}
            }
            lastFrameNs = System.nanoTime()

            if (sceneDirty) {
                sceneDirty = false
                uploadLakeBackground(host.skyPhase)
            }

            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_STENCIL_BUFFER_BIT)
            drawBackground()

            if (nativeHandle != 0L) {
                val t = lastFrameNs * 1e-9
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

        private fun stepMotion(t: Double): FloatArray {
            val dt = if (lastT < 0) 1f / 30f else (t - lastT).toFloat().coerceIn(0.001f, 0.05f)
            lastT = t
            val tf = t.toFloat()

            val px: Float; val py: Float; val pAge: Float
            val waveP: Float; val winkP: Float; val jumpP: Float
            val poseExp: String; val poseGes: String; val poseAge: Float; val poseW: Float
            synchronized(lock) {
                px = ptrX; py = ptrY; pAge = (t - ptrAt).toFloat()
                waveP = sat(((t - (tracks["wave"] ?: -20.0)) / 2.85).toFloat())
                winkP = sat(((t - (tracks["wink"] ?: -20.0)) / 2.35).toFloat())
                jumpP = sat(((t - (tracks["jump"] ?: -20.0)) / 2.18).toFloat())
                poseExp = curPoseExp; poseGes = curPoseGes
                poseAge = (t - curPoseStart).toFloat(); poseW = curPoseWeight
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

            var angleX = 105f * yaw - 10f * w
            var angleY = -120f * pitch - 25f * bow
            var angleZ = 87f * roll - 8f * w
            var eyeLOpen = 1f - maxOf(blink, joy, wink, bow)
            var eyeROpen = 1f - maxOf(blink, joy, bow)
            var eyeLSmile = maxOf(joy, wink, bow)
            var eyeRSmile = maxOf(joy, bow)
            var eyeBallX = ex
            var eyeBallY = -ey
            var browLY = 0.48f * k + 0.3f * focus
            var browRY = 0.52f * j + 0.3f * focus
            var mouthForm = 0.24f + 0.76f * maxOf(j, w, k)
            var cheek = 0.85f * k + 0.5f * j
            var bodyX = sway / 9f
            var bodyY = -9f * bow - 1.8f * breath
            var bodyZ = 25f * roll
            var hairFront = hair / 75f
            var hairSide = ribbon / 65f
            var hairBack = hair / 100f + flutter / 170f
            var extraX = sway * 0.0005f
            var extraY = (-lift * 0.0011f - bow * 0.10f - breath * 0.008f)
            var zoom = 0f

            // Blend AI / reply expression & gesture (without sleepy/doze)
            if (poseExp.isNotEmpty() && poseAge in 0f..3.2f) {
                fun env(s: Float, r: Float, h: Float, e: Float) = range(s, r, poseAge) * range(e, h, poseAge) * poseW
                val pw = env(0f, 0.32f, 2.2f, 3.15f)
                when (poseExp) {
                    "smile" -> {
                        mouthForm += pw * (1f - mouthForm)
                        eyeLSmile += pw * (1f - eyeLSmile); eyeRSmile += pw * (1f - eyeRSmile)
                        browLY += pw * (0.37f - browLY); browRY += pw * (0.37f - browRY)
                        cheek += pw * (0.6f - cheek)
                    }
                    "shy" -> {
                        cheek += pw * (1f - cheek); mouthForm += pw * (0.72f - mouthForm)
                        angleX += pw * (-9f - angleX); angleY += pw * (-11f - angleY); angleZ += pw * (-9f - angleZ)
                    }
                    "surprised" -> {
                        browLY += pw * (0.98f - browLY); browRY += pw * (0.98f - browRY)
                        mouthForm += pw * (-0.36f - mouthForm)
                        extraY += env(0f, 0.15f, 0.2f, 0.65f) * 0.05f
                    }
                    "worried" -> {
                        browLY += pw * (-0.62f - browLY); browRY += pw * (-0.47f - browRY)
                        mouthForm += pw * (-0.82f - mouthForm); angleZ += pw * (8f - angleZ)
                    }
                    "proud" -> {
                        browLY += pw * (0.56f - browLY); angleY += pw * (14f - angleY)
                        mouthForm += pw * (0.92f - mouthForm); cheek += pw * (0.36f - cheek)
                    }
                    "thinking" -> {
                        browLY += pw * (0.62f - browLY); eyeBallX += pw * (0.68f - eyeBallX); eyeBallY += pw * (0.67f - eyeBallY)
                        angleX += pw * (10f - angleX); angleZ += pw * (13f - angleZ)
                    }
                }
                when (poseGes) {
                    "nod" -> {
                        val dip = env(0.01f, 0.29f, 0.32f, 0.58f) + 0.72f * env(0.51f, 0.77f, 0.81f, 1.14f)
                        angleY -= 21f * dip; bodyY -= 3.7f * dip; extraY -= 0.04f * dip
                    }
                    "tilt" -> {
                        val f = env(0f, 0.49f, 1.38f, 2.33f)
                        angleZ += f * (-23f - angleZ)
                    }
                    "bow" -> {
                        val b = env(0.02f, 0.58f, 1.11f, 1.94f)
                        eyeLOpen *= 1f - b; eyeROpen *= 1f - b
                        angleY += b * (-29f - angleY); extraY -= 0.11f * b
                    }
                    "cheer" -> {
                        val up = env(0.25f, 0.52f, 1.11f, 1.83f)
                        angleY += up * 18f; angleZ += up * 16f; extraY += 0.07f * up
                    }
                    "listen" -> {
                        val f = env(0f, 0.46f, 1.52f, 2.24f)
                        zoom += 0.06f * f; angleZ += f * 18f
                    }
                    "recoil" -> {
                        val sh = env(0f, 0.15f, 0.32f, 0.75f)
                        zoom -= 0.08f * sh; extraY += 0.05f * sh
                    }
                }
            }

            // Mouth aperture strictly follows real audio RMS during speech
            val mouthY = if (host.speakingNow || host.mouthOpen > 0.02f) {
                spring("mouth", host.mouthOpen, dt, 42f, 0.85f)
            } else {
                spring("mouth", maxOf(0.5f * w, 0.7f * j, 0.3f * k), dt, 35f, 0.85f)
            }

            paramVal[0] = angleX; paramVal[1] = angleY; paramVal[2] = angleZ
            paramVal[3] = eyeLOpen; paramVal[4] = eyeROpen; paramVal[5] = eyeLSmile; paramVal[6] = eyeRSmile
            paramVal[7] = eyeBallX; paramVal[8] = eyeBallY
            paramVal[9] = browLY; paramVal[10] = browRY
            paramVal[11] = mouthY; paramVal[12] = mouthForm; paramVal[13] = cheek
            paramVal[14] = bodyX; paramVal[15] = bodyY; paramVal[16] = bodyZ
            paramVal[17] = hairFront; paramVal[18] = hairSide; paramVal[19] = hairBack
            paramVal[20] = 0.5f + 0.4f * breath

            // Exact bust-up framing matching original Echo Kohaku layout
            val scale = 4.12f * (1f + zoom)
            val offsetX = 0.47f + extraX
            val offsetY = -1.83f + extraY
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

        private fun drawBackground() {
            GLES20.glDisable(GLES20.GL_BLEND)
            GLES20.glDisable(GLES20.GL_STENCIL_TEST)
            GLES20.glUseProgram(bgProg)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bgTexId)
            GLES20.glUniform1i(bgTexLoc, 0)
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
                varying vec2 vUv;
                void main() { vUv = aUv; gl_Position = vec4(aPos, 0.0, 1.0); }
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
