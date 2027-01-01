package jp.kohaku.roomlink

import android.content.res.AssetManager
import android.os.SystemClock
import jp.nuits.muse.audio.AndroidMic24kCapture
import jp.nuits.muse.audio.AndroidPcm24kTrack
import jp.nuits.muse.audio.PlaybackEchoGuard
import jp.nuits.muse.audio.SoundPlayer
import jp.nuits.muse.protocol.*
import jp.nuits.muse.rtc.*
import jp.nuits.muse.wakeword.WakeWordBacklogException
import kotlinx.coroutines.*
import java.io.IOException
import java.util.TimeZone

/** One call, from the user's activation through admission, playback and hangup. */
internal class MuseCall(
    private val scope: CoroutineScope,
    private val assets: AssetManager,
    private val sound: SoundPlayer,
    private val micAllowed: () -> Boolean,
    private val post: (String, String) -> Unit,
) {
    @Volatile var generation = 0
        private set
    @Volatile private var closed = false
    @Volatile private var live: RealtimeCall? = null
    @Volatile private var captureUntil = Long.MAX_VALUE
    @Volatile private var remoteSpeaking = false
    private var capture: Job? = null
    private val echo = PlaybackEchoGuard()
    private val captions = mutableMapOf<String, String>()
    private val completed = mutableSetOf<String>()
    private val playback = CallPlayback { emit("say", it) }
    private val caller = CallCaptions { recognize("userCaption", it) }
    private val videoReply = CallCaptions { recognize("videoCaption", it) }
    private val input = CallInput { caller.accept(it) }
    private val silence = CallSilenceTimer(
        isBusy = { playback.busy || echo.isActive(sound) || input.backlogBytes() > 2 * RealtimeVoiceCall.FRAME_BYTES },
        onCountdown = { emit("count", it.toString()) }
    )

    private fun emit(what: String, text: String = "") {
        if (!closed) post(what, text)
    }

    private fun recognize(what: String, samples: ShortArray) {
        val epoch = generation
        CaptionWorker.submit(assets, samples, { !closed && epoch == generation }) { emit(what, it) }
    }

    /** Never started by a prewarmed transport. A single owner reads and releases AudioRecord. */
    fun buffer() {
        check(capture == null)
        capture = scope.launch {
            try {
                val lease = MicLease.acquire() ?: throw IOException("Microphone busy")
                lease.use {
                    ensureActive()
                    if (closed || !micAllowed()) throw IOException("Microphone disabled")
                    // Use the Echo's known rate. Probing the rate would open a throwaway
                    // recording and discard the first part of the user's question.
                    AndroidMic24kCapture(48000).use { mic ->
                        while (isActive && !closed && SystemClock.elapsedRealtime() < captureUntil) {
                            val frame = mic.nextCapturedFrame()
                            val now = SystemClock.elapsedRealtime()
                            if (closed || now >= captureUntil) break
                            if (!micAllowed()) throw IOException("Microphone disabled")
                            val pcm = frame.pcm24k
                            if (pcm.isEmpty()) continue
                            val start = (frame.captureEndElapsedMs ?: now) - pcm.size / 48
                            val muted = playback.busy || remoteSpeaking ||
                                echo.overlaps(sound, frame.earliestStartElapsedMs ?: start, now)
                            if (muted) pcm.fill(0)
                            input.deviceLatencyMs = mic.inputLatencyMs
                            input.offer(pcm, start, if (muted) 1.0 else frame.autoGainScale)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emit("captureError", if (e is WakeWordBacklogException)
                    "接続待ちの録音が上限に達しました" else "マイクを確認してください")
            } finally {
                input.close()
            }
        }
    }

    private fun videoEvent(e: VideoCallEvent) {
        when (e) {
            is VideoCallEvent.Connected -> emit("ready")
            is VideoCallEvent.VideoFrame -> Unit
            is VideoCallEvent.AudioLevel -> if (e.micRms == 0 && remoteSpeaking != e.speaking) {
                remoteSpeaking = e.speaking
                if (e.speaking) caller.finish() else {
                    echo.suppressFor(300)
                    videoReply.finish()
                }
                emit("videoSpeaking", e.speaking.toString())
            }
        }
    }

    private fun deliver(id: String, words: String) {
        val text = words.trim().take(4000)
        if (text.isEmpty() || !completed.add(id)) return
        if (completed.size > 100) completed.remove(completed.first())
        silence.reply(text)
        playback.enqueue(text)
    }

    @Synchronized private fun event(e: VoiceCallEvent) {
        if (closed) return
        when (e) {
            VoiceCallEvent.Ready -> emit("ready")
            is VoiceCallEvent.WorkingChanged -> if (e.working) emit("thinking")
            is VoiceCallEvent.ResponseStarted -> {
                val id = e.responseId.orEmpty()
                completed.remove(id)
                captions[id] = ""
            }
            is VoiceCallEvent.TranscriptDelta -> {
                val id = e.responseId.orEmpty()
                if (id in completed) return
                val text = (captions[id].orEmpty() + e.text).take(4000)
                captions[id] = text
                emit("caption", text)
            }
            is VoiceCallEvent.TranscriptDone -> {
                val id = e.responseId.orEmpty()
                val prior = captions.remove(id)
                deliver(id, e.text.ifBlank { prior.orEmpty() })
            }
            is VoiceCallEvent.ResponseDone -> {
                val id = e.responseId.orEmpty()
                val rest = captions.remove(id)
                if (e.status == null || e.status == "completed") deliver(id, rest.orEmpty())
            }
            else -> Unit
        }
    }

    fun played() {
        echo.suppressFor(350)
        playback.complete()
    }

    @Synchronized fun interrupt() {
        completed.addAll(captions.keys)
        generation++
        captions.clear()
        playback.clear()
        caller.reset()
        videoReply.reset()
        input.interrupt(SystemClock.elapsedRealtime() + 350L)
        scope.launch { runCatching { live?.bargeIn() } }
    }

    fun armReadyCue() = input.armReadyCue(SystemClock.elapsedRealtime())

    private fun stopCapture() {
        input.close()
        capture?.cancel()
    }

    fun end() {
        closed = true
        live?.requestHangup("user_hangup")
        stopCapture()
        caller.reset()
        videoReply.reset()
        playback.clear()
    }

    // Voice calls use the chosen local TTS speaker. Only video plays remote audio.
    private val silentSink = object : VoicePcmSink {
        override val queueCapacityBytes = RealtimeVoiceCall.FRAME_BYTES * 8
        override val queuedBytes = 0
        override fun writePcm(pcm: ByteArray) = 0
        override fun flushPcm() = 0
    }

    private fun videoSink(track: VoicePcmSink) = object : VoicePcmSink by track {
        override fun writePcm(pcm: ByteArray): Int {
            val queued = track.writePcm(pcm)
            videoReply.accept(pcm)
            return queued
        }
    }

    suspend fun run(standby: CallStandby, owner: String, vm: String, device: String, thread: String?, minutes: Int,
                    video: VideoH264Sink?, failedEnd: (String, ByteArray) -> Unit) {
        standby.use(owner, vm) { link ->
            if (closed) return@use
            val timeout = minutes.coerceIn(1, 60) * 60.0
            val current: RealtimeCall = if (video != null) {
                RealtimeVideoCall(link, device, video, threadId = thread, silenceTimer = silence,
                    overallTimeoutSec = timeout, overallGraceSec = DEFAULT_OVERALL_GRACE_SEC,
                    onRemoteCleanupFailed = failedEnd, onEvent = ::videoEvent)
            } else {
                RealtimeVoiceCall(link, device, silenceTimer = silence, threadId = thread, screen = true,
                    halfDuplex = true, holdMicDuringReplyTurn = true, timezone = TimeZone.getDefault().id,
                    overallTimeoutSec = timeout, overallGraceSec = DEFAULT_OVERALL_GRACE_SEC,
                    onRemoteCleanupFailed = failedEnd, onEvent = ::event).apply {
                    setTurnListener(object : VoiceTurnListener {
                        override fun onInputCommitted(turn: VoiceTurn) = caller.finish()
                    })
                }
            }
            live = current
            if (closed) { live = null; return@use }
            captureUntil = SystemClock.elapsedRealtime() + (timeout * 1000).toLong()
            val reason = try {
                if (video == null) current.run(input, silentSink)
                else AndroidPcm24kTrack(48000).use { current.run(input, videoSink(it)) }
            } finally {
                live = null
                stopCapture()
            }
            // The SDK observes its own stream, not the independent chibi-tts queue.
            // Let local playback complete within the same grace ceiling, never a second grace.
            if (reason == "overall_timeout" && video == null) {
                val deadline = captureUntil + (DEFAULT_OVERALL_GRACE_SEC * 1000).toLong()
                while (!closed && playback.busy && SystemClock.elapsedRealtime() < deadline) delay(40)
            }
        }
    }
}
