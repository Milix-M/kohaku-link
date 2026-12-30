package jp.kohaku.roomlink

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.*
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Lightweight Camera2 tracker for Echo Show 5:
 *  - Gaze tracking from motion centroid (~4 fps, 64x48 luma subsample)
 *  - Nearby motion wake-up during night quiet mode
 *  - On-demand JPEG snapshot for "Photo Question" (sent only after user confirmation)
 */
internal class CameraTracker(
    private val context: Context,
    private val onMotion: (x: Float, y: Float, nearby: Boolean) -> Unit
) {
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var prevGray: IntArray? = null
    private var lastSampleMs = 0L
    private var stableNearby = 0
    private val pendingSnap = AtomicReference<((ByteArray?) -> Unit)?>(null)
    @Volatile var running: Boolean = false
        private set

    fun start(): Boolean {
        if (running) return true
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return false
        val mgr = context.getSystemService(CameraManager::class.java) ?: return false
        val camId = runCatching {
            mgr.cameraIdList.firstOrNull { id ->
                mgr.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            } ?: mgr.cameraIdList.firstOrNull()
        }.getOrNull() ?: return false

        val ht = HandlerThread("Kohaku-Cam").apply { start() }
        val h = Handler(ht.looper)
        thread = ht; handler = h
        running = true

        val ir = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 2)
        ir.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try { processImage(img) } finally { img.close() }
        }, h)
        reader = ir

        try {
            mgr.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    if (!running) { cam.close(); return }
                    device = cam
                    try {
                        val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(ir.surface)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, android.util.Range(4, 8))
                        }
                        @Suppress("DEPRECATION")
                        cam.createCaptureSession(listOf(ir.surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                if (!running) { s.close(); return }
                                session = s
                                runCatching { s.setRepeatingRequest(req.build(), null, h) }
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) { stop() }
                        }, h)
                    } catch (_: Exception) { stop() }
                }
                override fun onDisconnected(cam: CameraDevice) { stop() }
                override fun onError(cam: CameraDevice, error: Int) { stop() }
            }, h)
            return true
        } catch (e: Exception) {
            Log.w("KohakuCam", "Cannot open camera: " + e.javaClass.simpleName)
            stop()
            return false
        }
    }

    fun captureJpeg(callback: (ByteArray?) -> Unit) {
        if (!running) {
            callback(null)
            return
        }
        pendingSnap.set(callback)
    }

    fun stop() {
        running = false
        pendingSnap.getAndSet(null)?.invoke(null)
        runCatching { session?.close() }; session = null
        runCatching { device?.close() }; device = null
        runCatching { reader?.close() }; reader = null
        thread?.quitSafely(); thread = null; handler = null
        prevGray = null
        stableNearby = 0
    }

    private fun processImage(img: Image) {
        pendingSnap.getAndSet(null)?.let { cb ->
            cb(runCatching { yuvToJpeg(img) }.getOrNull())
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastSampleMs < 250L) return
        lastSampleMs = now

        val w = img.width; val h = img.height
        val yPlane = img.planes[0]
        val buf = yPlane.buffer
        val rowStride = yPlane.rowStride
        val pixStride = yPlane.pixelStride
        val gw = 64; val gh = 48
        val gray = IntArray(gw * gh)
        var idx = 0
        for (gy in 0 until gh) {
            val sy = gy * h / gh
            val rowOff = sy * rowStride
            for (gx in 0 until gw) {
                val sx = gx * w / gw
                val pos = rowOff + sx * pixStride
                gray[idx++] = if (pos < buf.limit()) (buf.get(pos).toInt() and 0xFF) else 0
            }
        }
        val prev = prevGray
        prevGray = gray
        if (prev == null) return

        var deltaSum = 0
        for (i in gray.indices) deltaSum += gray[i] - prev[i]
        val avgDelta = deltaSum / gray.size

        var count = 0; var sx = 0; var sy = 0
        for (i in gray.indices) {
            if (abs(gray[i] - prev[i] - avgDelta) > 22) {
                count++
                sx += i % gw
                sy += i / gw
            }
        }
        if (count in 30..(gray.size * 55 / 100) && abs(avgDelta) < 28) {
            val nx = (1f - 2f * (sx.toFloat() / count) / gw) * 0.94f
            val ny = (2f * (sy.toFloat() / count) / gh - 1f) * 0.8f
            val big = count > gray.size / 14
            if (big) stableNearby++ else stableNearby = 0
            onMotion(nx, ny, stableNearby >= 2)
        } else {
            stableNearby = 0
        }
    }

    private fun yuvToJpeg(img: Image): ByteArray {
        val w = img.width; val h = img.height
        val yBuf = img.planes[0].buffer
        val uBuf = img.planes[1].buffer
        val vBuf = img.planes[2].buffer
        val yRow = img.planes[0].rowStride; val yPix = img.planes[0].pixelStride
        val uRow = img.planes[1].rowStride; val uPix = img.planes[1].pixelStride
        val vRow = img.planes[2].rowStride; val vPix = img.planes[2].pixelStride
        val nv21 = ByteArray(w * h * 3 / 2)
        var dst = 0
        for (row in 0 until h) {
            val off = row * yRow
            for (col in 0 until w) {
                nv21[dst++] = yBuf.get(off + col * yPix)
            }
        }
        for (row in 0 until h / 2) {
            val vOff = row * vRow
            val uOff = row * uRow
            for (col in 0 until w / 2) {
                nv21[dst++] = vBuf.get(vOff + col * vPix)
                nv21[dst++] = uBuf.get(uOff + col * uPix)
            }
        }
        val out = ByteArrayOutputStream()
        YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), 82, out)
        return out.toByteArray()
    }
}
