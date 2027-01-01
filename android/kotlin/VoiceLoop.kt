package jp.kohaku.roomlink

import android.Manifest
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.*

/**
 * Native 16 kHz foreground microphone loop:
 *  - Local standby detection of Kohaku, Hey Muse and the registered character name
 *  - Utterance endpoint capture (normalized + padded <= 8 s) for Muse voice or local chibi-asr
 *  - 3-second sensitivity calibration trace
 */
internal class VoiceLoop(private val context: Context) {
    interface Listener {
        fun onWakeDetected()
        fun onListenTick(secondsLeft: Int)
        fun onUtterance(pcm16k: ShortArray)
        fun onListenEnded(reason: String)
        fun onTuneFrame(level: Float, score: Float?)
        fun onTuneFinished()
    }

    enum class Mode { STOPPED, WAKE, LISTEN, TUNE }

    private val ui = Handler(Looper.getMainLooper())
    private val gen = AtomicInteger(0)
    @Volatile var mode: Mode = Mode.STOPPED
        private set
    @Volatile var threshold: Double = 1.0
    @Volatile var listenTimeoutSec: Int = 9
    @Volatile var wakeEnabled: Boolean = true
    @Volatile var listener: Listener? = null

    private var worker: Thread? = null
    @Volatile var recording = false
        private set
    @Volatile private var suppressUntilMs: Long = 0L
    private var familySetup = false

    @Synchronized fun familySetup(active: Boolean) {
        familySetup = active
        if (active) stop()
    }

    // Endpoint state for LISTEN mode
    @Volatile private var listenDeadlineMs: Long = 0L
    @Volatile private var listenRequestSeq: Int = 0
    @Volatile private var tuneFrames: Int = 0
    @Volatile private var tuneThreshold = 1.0

    fun suppress(ms: Long) {
        suppressUntilMs = maxOf(suppressUntilMs, SystemClock.elapsedRealtime() + ms)
    }

    @Synchronized fun startWake() {
        if (mode == Mode.LISTEN) listenRequestSeq++
        if (familySetup || !wakeEnabled || WakeService.blocked(context)) {
            stop()
            return
        }
        mode = Mode.WAKE
        ensureThread()
    }

    @Synchronized fun startListen(timeoutSec: Int = listenTimeoutSec) {
        listenTimeoutSec = timeoutSec
        listenDeadlineMs = SystemClock.elapsedRealtime() + timeoutSec * 1000L
        listenRequestSeq++
        mode = Mode.LISTEN
        ensureThread()
    }

    @Synchronized fun startTune(value: Double) {
        // Discard an unfinished candidate and pending callbacks from a previous test.
        stop()
        tuneThreshold = value
        tuneFrames = 0
        mode = Mode.TUNE
        ensureThread()
    }

    @Synchronized private fun stopTune(epoch: Int) {
        // Stay idle while the dialog is open. Its dismiss callback resumes standby.
        if (gen.get() == epoch && mode == Mode.TUNE) mode = Mode.STOPPED
    }

    @Synchronized fun stop() {
        mode = Mode.STOPPED
        gen.incrementAndGet()
        worker = null
    }

    @Synchronized private fun finishMode(epoch: Int, expected: Mode, seq: Int = listenRequestSeq) {
        if (gen.get() == epoch && mode == expected && seq == listenRequestSeq) {
            mode = if (wakeEnabled && !WakeService.blocked(context)) Mode.WAKE else Mode.STOPPED
        }
    }

    @Synchronized
    private fun ensureThread() {
        if (worker?.isAlive == true) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        if (WakeService.muted(context)) return
        val epoch = gen.incrementAndGet()
        val t = Thread({ loop(epoch) }, "Kohaku-Mic")
        worker = t
        t.start()
    }

    private fun loop(epoch: Int) {
        var audio: AudioRecord? = null
        var lease: MicLease? = null
        var stream: MultiWake? = null
        try {
            val wake = MultiWake(context)
            stream = wake
            val rate = 16000
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0 || gen.get() != epoch) return
            lease = MicLease.acquire() ?: return
            if (gen.get() != epoch || WakeService.muted(context)) return
            audio = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(min * 2, 6400)
            )
            if (audio.state != AudioRecord.STATE_INITIALIZED || gen.get() != epoch) return
            audio.startRecording()
            if (audio.recordingState != AudioRecord.RECORDSTATE_RECORDING) return

            recording = true
            val frame = ShortArray(WakeDetector.FRAME)
            var filled = 0
            var ticks = 0

            // Utterance endpoint variables
            var epSeq = -1
            var epBase = 0.002
            var epActive = false
            var epLoud = 0
            var epQuiet = 0
            var longestPause = 0
            var epCount = 0
            val epAudio = ArrayList<ShortArray>(420)
            var lastSecReported = -1

            fun resetEndpoint() {
                epBase = 0.002
                epActive = false
                epLoud = 0
                epQuiet = 0
                longestPause = 0
                epCount = 0
                epAudio.clear()
                lastSecReported = -1
            }

            while (gen.get() == epoch && mode != Mode.STOPPED) {
                val n = audio.read(frame, filled, frame.size - filled, AudioRecord.READ_BLOCKING)
                if (n <= 0 || gen.get() != epoch) break
                filled += n
                if (filled < frame.size) continue
                filled = 0
                if (++ticks % 25 == 0 && WakeService.muted(context)) break

                val now = SystemClock.elapsedRealtime()
                val curMode = mode

                if (curMode != Mode.WAKE && curMode != Mode.TUNE) wake.reset()
                if (curMode == Mode.TUNE) {
                    var pwr = 0.0
                    for (s in frame) { val v = s / 32768.0; pwr += v * v }
                    val lvl = sqrt(pwr / frame.size).toFloat()
                    fun test(input: ShortArray) = wake.feedStandard(input, tuneThreshold, test = true)
                    val sc = test(if (tuneFrames < 150) frame else ShortArray(WakeDetector.FRAME))
                    val scoreVal = if (sc.isFinite()) sc.toFloat() else null
                    ui.post { if (gen.get() == epoch) listener?.onTuneFrame(lvl, scoreVal) }
                    tuneFrames++
                    if (tuneFrames == 150) {
                        val silence = ShortArray(WakeDetector.FRAME)
                        for (k in 0 until WakeDetector.MAX_SILENCE_FRAMES) {
                            val tailSc = test(silence)
                            if (tailSc.isFinite()) {
                                val f = tailSc.toFloat()
                                ui.post { if (gen.get() == epoch) listener?.onTuneFrame(0f, f) }
                            }
                        }
                    }
                    // Allow a trailing local name match to finish while draining the mic.
                    if (tuneFrames >= 150 && (!wake.decoding || tuneFrames >= 260)) {
                        val tail = test(ShortArray(WakeDetector.FRAME))
                        if (tail.isFinite()) ui.post { if (gen.get() == epoch) listener?.onTuneFrame(0f, tail.toFloat()) }
                        wake.reset()
                        stopTune(epoch)
                        ui.post { if (gen.get() == epoch) listener?.onTuneFinished() }
                    }
                    continue
                }

                if (now < suppressUntilMs) {
                    wake.reset()
                    resetEndpoint()
                    continue
                }

                if (curMode == Mode.WAKE) {
                    resetEndpoint()
                    val sc = wake.feed(frame, threshold)
                    if (sc >= threshold && !WakeService.blocked(context)) {
                        wake.reset()
                        ui.post { if (gen.get() == epoch && mode == Mode.WAKE && wakeEnabled) listener?.onWakeDetected() }
                    }
                } else if (curMode == Mode.LISTEN) {
                    val seq = listenRequestSeq
                    if (epSeq != seq) {
                        epSeq = seq
                        wake.reset()
                        resetEndpoint()
                    }
                    var power = 0.0
                    for (s in frame) { val v = s / 32768.0; power += v * v }
                    val level = sqrt(power / frame.size)
                    val above = level > maxOf(if (epActive) 0.004 else 0.007, epBase * (if (epActive) 1.95 else 3.15))
                    if (!epActive && !above) epBase += (minOf(0.04, level) - epBase) * 0.044
                    epAudio.add(frame.copyOf())
                    if (!epActive) {
                        if (epAudio.size > 12) epAudio.removeAt(0)
                        epCount = if (above) epCount + 1 else maxOf(0, epCount - 1)
                        if (epCount >= 3) { epActive = true; epLoud = epCount }
                        val left = maxOf(0, ((listenDeadlineMs - now + 999) / 1000).toInt())
                        if (left != lastSecReported) {
                            lastSecReported = left
                            ui.post { if (gen.get() == epoch && seq == listenRequestSeq) listener?.onListenTick(left) }
                        }
                        if (now >= listenDeadlineMs) {
                            resetEndpoint()
                            finishMode(epoch, Mode.LISTEN, seq)
                            ui.post { if (gen.get() == epoch && seq == listenRequestSeq) listener?.onListenEnded("待機に戻りました") }
                        }
                    } else {
                        if (above) {
                            epLoud++
                            longestPause = maxOf(longestPause, epQuiet)
                        }
                        epQuiet = if (above) 0 else epQuiet + 1
                        val speechFrames = epAudio.size - epQuiet
                        if (speechFrames * WakeDetector.FRAME > 16000 * 8) {
                            resetEndpoint()
                            finishMode(epoch, Mode.LISTEN, seq)
                            ui.post { if (gen.get() == epoch && seq == listenRequestSeq) listener?.onListenEnded("8秒以内で話してね。") }
                            continue
                        }
                        if (epQuiet >= KohakuPolicy.endpointFrames(epLoud, longestPause) || epAudio.size >= 400) {
                            val ready = epLoud >= 7
                            val trimFrames = maxOf(0, epAudio.size - maxOf(0, epQuiet - 6))
                            val pcm = if (ready && trimFrames > 0) prepareUtterance(epAudio, trimFrames) else null
                            resetEndpoint()
                            finishMode(epoch, Mode.LISTEN, seq)
                            if (pcm != null) {
                                ui.post { if (gen.get() == epoch && seq == listenRequestSeq) listener?.onUtterance(pcm) }
                            } else {
                                ui.post { if (gen.get() == epoch && seq == listenRequestSeq) listener?.onListenEnded("聞き取れませんでした。") }
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w("KohakuMic", "Mic loop ended: " + e.javaClass.simpleName)
        } finally {
            if (audio != null) {
                runCatching { audio.stop() }
                runCatching { audio.release() }
            }
            if (audio != null) recording = false
            lease?.close()
            stream?.close()
            // Ignore a retired worker, including one that was waiting for RTC to release the mic.
            ui.post {
                if (gen.get() != epoch) return@post
                worker = null
                if (mode != Mode.STOPPED) ui.postDelayed({
                    if (gen.get() == epoch && mode != Mode.STOPPED) ensureThread()
                }, 650L)
            }
        }
    }

    private fun prepareUtterance(frames: List<ShortArray>, countFrames: Int): ShortArray {
        val maxSamples = 16000 * 8
        val rawLen = minOf(countFrames * WakeDetector.FRAME, maxSamples)
        val pad = minOf(3200, maxOf(0, (maxSamples - rawLen) / 2))
        val len = minOf(rawLen, maxSamples - pad * 2)
        var peak = 0f
        var idx = 0
        for (f in 0 until countFrames) {
            val row = frames[f]
            for (j in row.indices) {
                if (idx >= len) break
                val a = abs(row[j] / 32768f)
                if (a > peak) peak = a
                idx++
            }
            if (idx >= len) break
        }
        val gain = if (peak >= 0.015f && peak < 0.5f) minOf(4.5f, 0.75f / peak) else 1f
        val out = ShortArray(len + pad * 2)
        idx = 0
        for (f in 0 until countFrames) {
            val row = frames[f]
            for (j in row.indices) {
                if (idx >= len) break
                val v = ((row[j] / 32768f) * gain).coerceIn(-1f, 1f)
                out[pad + idx] = (v * 32767f).roundToInt().toShort()
                idx++
            }
            if (idx >= len) break
        }
        return out
    }
}
