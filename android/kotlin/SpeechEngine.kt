package jp.kohaku.roomlink

import android.content.res.AssetManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.*

/** Keep text processing off the UI thread. Both finish and cancel release waiting workers. */
internal class CallSpeech(private val first: String) {
    private val finalText = CompletableFuture<String>()
    val transcript: String get() = finalText.get()
    private val suffix by lazy { KohakuPolicy.remainingSpeech(first, transcript) }

    fun finish(text: String) { finalText.complete(text) }
    fun cancel() { finalText.complete("") }
    fun remaining(): List<String> = suffix
}

/**
 * Native ARMv7 NEON chibi-tts synthesis with next-chunk prefetch, AudioTrack playback,
 * real-time RMS mouth envelope, voice gain dB, and synthesized earcon chimes.
 */
internal class SpeechEngine(
    private val assets: AssetManager,
    private val gainDbProvider: () -> Int,
    private val onMouth: (Float) -> Unit,
    private val onFirstSynthBusy: (Boolean) -> Unit = {}
) {
    private val ui = Handler(Looper.getMainLooper())
    private val synthPool = Executors.newSingleThreadExecutor { r -> Thread(r, "Kohaku-TTS").apply { isDaemon = true } }
    private val playPool = Executors.newSingleThreadExecutor { r -> Thread(r, "Kohaku-Audio").apply { isDaemon = true } }
    private val chimePool = Executors.newSingleThreadExecutor { r -> Thread(r, "Kohaku-Chime").apply { isDaemon = true } }
    private val generation = AtomicInteger(0)
    private var incoming: CallSpeech? = null
    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile var speaking: Boolean = false
        private set

    fun warmAsync(onDone: ((Boolean) -> Unit)? = null) {
        synthPool.execute {
            val ok = LocalSpeech.warm(assets)
            if (onDone != null) ui.post { onDone(ok) }
        }
    }

    fun stop() {
        generation.incrementAndGet()
        incoming?.cancel()
        incoming = null
        speaking = false
        onFirstSynthBusy(false)
        val t = activeTrack
        activeTrack = null
        if (t != null) {
            runCatching { t.pause(); t.flush(); t.stop(); t.release() }
        }
        onMouth(0f)
    }

    fun speak(
        parts: List<String>,
        voiceIndex: Int,
        onChunkStart: (chunk: String, index: Int) -> Unit,
        onComplete: (lastChunk: String, failed: Boolean) -> Unit
    ) = play(parts, null, voiceIndex, onChunkStart, onComplete)

    fun speakCall(
        text: String,
        firstPhrase: Boolean,
        voiceIndex: Int,
        onChunkStart: (chunk: String, index: Int) -> Unit,
        onComplete: (lastChunk: String, failed: Boolean) -> Unit
    ) {
        if (firstPhrase) play(listOf(text), CallSpeech(text), voiceIndex, onChunkStart, onComplete)
        else speak(KohakuPolicy.sentences(text), voiceIndex, onChunkStart, onComplete)
    }

    fun finishCall(text: String) { incoming?.finish(text) }

    private fun play(
        parts: List<String>,
        stream: CallSpeech?,
        voiceIndex: Int,
        onChunkStart: (String, Int) -> Unit,
        onComplete: (String, Boolean) -> Unit
    ) {
        val clean = parts.map { it.trim() }.filter { it.isNotEmpty() }
        stop()
        val gen = generation.get()
        if (clean.isEmpty()) {
            ui.post { if (generation.get() == gen) onComplete("", false) }
            return
        }
        incoming = stream
        // One chunk ahead at most. For an early phrase this prefetch waits for
        // transcript.done while the first audio is already playing.
        fun prefetch(i: Int): Future<Pair<String, ShortArray?>?> = synthPool.submit<Pair<String, ShortArray?>?> {
            if (generation.get() != gen) return@submit null
            val text = clean.getOrNull(i) ?: stream?.remaining()?.getOrNull(i - clean.size) ?: return@submit null
            if (generation.get() != gen) return@submit null
            text to LocalSpeech.speak(assets, text, voiceIndex)
        }
        playPool.execute {
            var lastShown = ""
            var failed = false
            try {
                if (generation.get() != gen) return@execute
                // Give CPU full headroom during initial chunk synthesis before audio playback starts.
                onFirstSynthBusy(true)
                var next = prefetch(0)
                var index = 0
                while (generation.get() == gen) {
                    val i = index++
                    val (chunk, pcm) = next.get() ?: break
                    if (i == 0) onFirstSynthBusy(false)
                    if (generation.get() != gen) return@execute
                    if (pcm == null || pcm.isEmpty()) {
                        failed = true
                        break
                    }
                    val more = stream != null || index < clean.size
                    if (more) next = prefetch(index)
                    lastShown = chunk
                    speaking = true
                    playPcm24k(pcm, gen) {
                        ui.post { if (generation.get() == gen) onChunkStart(chunk, i) }
                    }
                    if (!more) break
                }
            } catch (_: Throwable) {
                failed = true
            } finally {
                onFirstSynthBusy(false)
                if (generation.get() == gen) {
                    speaking = false
                    onMouth(0f)
                    // Even if the first synthesis failed, show the complete final caption.
                    val shown = if (failed && stream != null) stream.transcript else lastShown
                    val err = failed
                    ui.post {
                        if (generation.get() == gen) {
                            incoming = null
                            onComplete(shown, err)
                        }
                    }
                }
            }
        }
    }

    private fun playPcm24k(pcm: ShortArray, gen: Int, onStarted: () -> Unit) {
        val sampleRate = 24000
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val bufBytes = maxOf(minBuf, 4800)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(bufBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        activeTrack = track
        try {
            if (generation.get() != gen) return
            val gain = 10.0.pow(gainDbProvider() / 20.0).toFloat()
            val chunkSize = 960 // 40ms at 24kHz for smooth 25Hz mouth lip-sync
            val out = ShortArray(chunkSize)
            track.play()
            var fired = false
            var offset = 0
            while (offset < pcm.size && generation.get() == gen) {
                val n = minOf(chunkSize, pcm.size - offset)
                var sumSq = 0.0
                for (i in 0 until n) {
                    var s = (pcm[offset + i] / 32768f) * gain
                    // Soft limiter to prevent clipping at +6/+9 dB
                    if (abs(s) > 0.85f) s = sign(s) * (0.85f + 0.14f * tanh((abs(s) - 0.85f) * 6f))
                    val v = (s.coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
                    out[i] = v
                    sumSq += s * s
                }
                val rms = sqrt(sumSq / n).toFloat()
                onMouth(minOf(1f, rms * 8.5f))
                if (!fired) {
                    fired = true
                    onStarted()
                }
                val written = track.write(out, 0, n, AudioTrack.WRITE_BLOCKING)
                if (written <= 0) break
                offset += n
            }
            if (generation.get() == gen) {
                // Pad short silence so tail finishes cleanly
                val tail = ShortArray(1200)
                track.write(tail, 0, tail.size, AudioTrack.WRITE_BLOCKING)
            }
        } finally {
            onMouth(0f)
            if (activeTrack === track) activeTrack = null
            runCatching { track.stop(); track.release() }
        }
    }

    fun playCue(kind: String, onComplete: (() -> Unit)? = null) {
        chimePool.execute {
            try {
                when (kind) {
                    "ready" -> playTone(700.0, 140, 0.14)
                    "sent" -> playTone(980.0, 110, 0.09)
                    "end" -> { playTone(580.0, 100, 0.09); playTone(410.0, 140, 0.09) }
                    "alarm" -> { playTone(784.0, 150, 0.22); playTone(988.0, 150, 0.22); playTone(1175.0, 220, 0.22) }
                }
            } finally {
                onComplete?.invoke()
            }
        }
    }

    private fun playTone(freqHz: Double, durationMs: Int, amp: Double) {
        val sr = 24000
        val count = sr * durationMs / 1000
        val pcm = ShortArray(count)
        for (i in 0 until count) {
            val env = when {
                i < 240 -> i / 240.0
                i > count - 480 -> (count - i) / 480.0
                else -> 1.0
            }.coerceIn(0.0, 1.0)
            pcm[i] = (sin(2.0 * PI * freqHz * i / sr) * amp * env * 32767.0).roundToInt().toShort()
        }
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(sr).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT), pcm.size * 2))
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        try {
            track.write(pcm, 0, pcm.size)
            track.play()
            Thread.sleep(durationMs.toLong() + 30L)
        } catch (_: Throwable) {
        } finally {
            runCatching { track.stop(); track.release() }
        }
    }

    fun shutdown() {
        stop()
        synthPool.shutdownNow()
        playPool.shutdownNow()
        chimePool.shutdownNow()
    }
}
