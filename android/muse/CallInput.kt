package jp.kohaku.roomlink

import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.protocol.VoicePcmSource
import jp.nuits.muse.wakeword.PreRollFrameBuffer
import kotlinx.coroutines.channels.Channel
import java.io.Closeable

/**
 * One queue per explicit call. No wake-detector frames are imported. The SDK paces
 * the backlog at its catch-up rate, including on the RTC video input path.
 */
internal class CallInput(
    private val onAudio: (ByteArray) -> Unit,
) : VoicePcmSource, Closeable {
    private val frames = PreRollFrameBuffer(maxPreRollBytes = 0)
    private val available = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var closed = false
    private var lastVoiceMs = Long.MIN_VALUE
    @Volatile var deviceLatencyMs = 0L
    override val realtime = true
    override var autoGainScale = 1.0
        private set

    init { frames.startCapture(includePreRoll = false) }

    override fun backlogBytes() = frames.backlogBytes()
    override val inputLatencyMs: Long
        get() = (deviceLatencyMs + backlogBytes() * 1000L / (2 * RealtimeVoiceCall.SAMPLE_RATE))
            .coerceIn(0L, RealtimeVoiceCall.MAX_DEVICE_LATENCY_MS)

    // Suppress the ready chime at capture time only. Muting at dequeue would erase
    // the beginning of the question already recorded while the connection opened.
    @Synchronized fun armReadyCue(nowMs: Long): Boolean {
        if (closed || lastVoiceMs >= nowMs - 500L) return false
        frames.muteUntil(nowMs + 300L)
        return true
    }

    @Synchronized fun interrupt(untilMs: Long) {
        if (closed) return
        frames.reset()
        frames.startCapture(includePreRoll = false, muteUntilElapsedMs = untilMs)
    }

    @Synchronized fun offer(pcm: ByteArray, captureStartMs: Long, scale: Double) {
        if (closed) return
        if (RealtimeVoiceCall.pcmRms(pcm) >= 190) lastVoiceMs = captureStartMs
        frames.pushFrame(pcm, captureStartMs, scale)
        available.trySend(Unit)
    }

    @Synchronized fun poll(): ByteArray? {
        val frame = frames.pollTriggeredBufferedFrame() ?: return null
        autoGainScale = frame.autoGainScale
        onAudio(frame.pcm)
        return frame.pcm
    }

    override suspend fun nextFrame(): ByteArray? {
        while (!closed) {
            poll()?.let { return it }
            if (available.receiveCatching().isClosed) break
        }
        return null
    }

    @Synchronized override fun close() {
        closed = true
        frames.reset()
        available.close()
    }
}
