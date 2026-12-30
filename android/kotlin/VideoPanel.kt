package jp.kohaku.roomlink

import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout
import jp.nuits.muse.video.AndroidH264SurfaceDecoder

/** One decoder per call. The remote picture is never a camera preview. */
internal class VideoPanel(context: Context) : FrameLayout(context), TextureView.SurfaceTextureListener {
    private val picture = TextureView(context)
    private var target: Surface? = null
    var controlWidth = 0
    private var videoWidth = 0
    private var videoHeight = 0
    private var closed = false
    val decoder = AndroidH264SurfaceDecoder(
        onFirstFrameRendered = { w, h -> resize(w, h) },
        onVideoSizeChanged = { w, h -> resize(w, h) }
    )

    init {
        setBackgroundColor(0xFF101021.toInt())
        picture.surfaceTextureListener = this
        addView(picture, LayoutParams(-1, -1))
        isClickable = true
    }

    private fun resize(w: Int, h: Int) {
        post {
            if (!closed) {
                videoWidth = w
                videoHeight = h
                fit()
            }
        }
    }

    private fun fit() {
        if (videoWidth <= 0 || videoHeight <= 0 || picture.width == 0 || picture.height == 0) return
        val ratio = videoWidth.toFloat() * picture.height / (videoHeight.toFloat() * picture.width)
        picture.setTransform(Matrix().apply {
            setScale(minOf(1f, ratio), minOf(1f, 1f / ratio), picture.width / 2f, picture.height / 2f)
            // Centre portrait video in the free space beside the call controls.
            if (picture.width > picture.height && ratio < 1f) {
                val free = picture.width * (1f - ratio)
                postTranslate(minOf(controlWidth.toFloat(), free) / 2f, 0f)
            }
        })
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, w: Int, h: Int) {
        if (closed) return
        target = Surface(texture)
        decoder.attachSurface(target)
        fit()
    }
    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, w: Int, h: Int) = fit()
    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        decoder.attachSurface(null)
        target?.release()
        target = null
        return true
    }

    fun close() {
        closed = true
        decoder.release()
        target?.release()
        target = null
        picture.surfaceTextureListener = null
    }
}
