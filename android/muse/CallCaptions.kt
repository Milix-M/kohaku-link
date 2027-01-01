package jp.kohaku.roomlink

import android.content.res.AssetManager
import android.os.Handler
import android.os.Looper
import android.os.Process
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/** One low priority recognizer for both sides. Neither RTC nor the TTS thread waits for it. */
internal object CaptionWorker {
    private val main = Handler(Looper.getMainLooper())
    private val worker = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(2)) { task ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            task.run()
        }, "Kohaku-Captions")
    }

    private class Task(
        val assets: AssetManager,
        val samples: ShortArray,
        val valid: () -> Boolean,
        val display: (String) -> Unit,
    ) : Runnable {
        override fun run() {
            val words = try { LocalSpeech.transcribe(assets, samples).orEmpty().trim() }
                finally { samples.fill(0) }
            if (words.isNotEmpty()) main.post { if (valid()) display(words) }
        }
    }

    /** Takes ownership of samples. Only the main thread reads the caller's UI state. */
    @Synchronized fun submit(assets: AssetManager, samples: ShortArray, valid: () -> Boolean, display: (String) -> Unit) {
        if (worker.queue.remainingCapacity() == 0) (worker.queue.poll() as? Task)?.samples?.fill(0)
        worker.execute(Task(assets, samples, valid, display))
    }
}

/**
 * Muse sends only the reply transcript on voice calls, and no transcripts on
 * video calls. Segment each missing side locally, without opening another mic.
 * Both SDK streams are 24 kHz PCM16LE, with arbitrary packet boundaries.
 */
internal class CallCaptions(private val submit: (ShortArray) -> Unit) {
    private companion object {
        const val FRAME = 320 // 20 ms at 16 kHz
        const val LEAD = 8 * FRAME
        const val PAD = 5 * FRAME
        const val LIMIT = 230 * FRAME
    }
    private val pcm = ShortArray(LIMIT)
    private var size = 0
    private var phase = 0
    private var first = 0
    private var middle = 0
    private var noise = 65.0
    private var voiced = 0
    private var quiet = 0

    @Synchronized fun accept(data: ByteArray) {
        var i = 0
        while (i + 1 < data.size) {
            val sample = (data[i].toInt() and 255) or (data[i + 1].toInt() shl 8)
            i += 2
            when (phase++) {
                0 -> first = sample
                1 -> middle = sample
                else -> {
                    phase = 0
                    // Area average over each 1.5 source samples.
                    pcm[size++] = ((first * 2 + middle) / 3).toShort()
                    pcm[size++] = ((sample * 2 + middle) / 3).toShort()
                    if (size % FRAME == 0) observe()
                }
            }
        }
    }

    private fun observe() {
        var energy = 0.0
        for (i in size - FRAME until size) energy += pcm[i].toDouble() * pcm[i]
        val rms = sqrt(energy / FRAME)
        val active = voiced >= 3
        val speech = if (active) rms > maxOf(125.0, noise * 1.8) else rms > maxOf(210.0, noise * 3)
        if (speech) {
            voiced++
            quiet = 0
        } else if (active) {
            quiet++
        } else {
            voiced = 0
            noise += (rms.coerceAtMost(500.0) - noise) * 0.035
        }
        if (voiced < 3 && size > LEAD) {
            pcm.copyInto(pcm, 0, size - LEAD, size)
            size = LEAD
        }
        if (quiet >= 18 || size == LIMIT) finish()
    }

    @Synchronized fun finish() {
        if (voiced >= 4) {
            val end = size - quiet * FRAME
            val samples = ShortArray(end + 2 * PAD)
            pcm.copyInto(samples, PAD, 0, end)
            submit(samples)
        }
        reset()
    }

    @Synchronized fun reset() {
        pcm.fill(0, 0, size)
        phase = 0
        first = 0
        middle = 0
        size = 0
        quiet = 0
        voiced = 0
    }
}
