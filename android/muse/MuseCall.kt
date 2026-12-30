package jp.kohaku.roomlink

import jp.nuits.muse.audio.AndroidMic24kCapture
import jp.nuits.muse.audio.AndroidPcm24kTrack
import jp.nuits.muse.rtc.*
import jp.nuits.muse.protocol.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.TimeZone
import java.io.IOException

/** Voice calls use local TTS. Video calls play Muse audio synchronized with the remote video. */
internal class MuseCall(private val scope: CoroutineScope,private val post:(JSONObject)->Unit) {
    private val silence = CallSilenceTimer { if (!held()) emit("count",it.toString()) }
    private val playback = CallPlayback { emit("say", it) }
    @Volatile var generation = 0
        private set
    @Volatile private var until=0L
    @Volatile private var closed=false
    @Volatile private var live:RealtimeCall?=null
    var soundPlaying: () -> Boolean = { false }
    private var remoteSpeaking = false

    private fun videoEvent(e: VideoCallEvent) {
        when (e) {
            is VideoCallEvent.Connected -> emit("ready")
            is VideoCallEvent.VideoFrame -> Unit
            is VideoCallEvent.AudioLevel -> if (e.micRms == 0 && remoteSpeaking != e.speaking) {
                remoteSpeaking = e.speaking
                emit("videoSpeaking", e.speaking.toString())
            }
        }
    }
    private val captureLock = Any()
    private var mic: AndroidMic24kCapture? = null
    private var lease: MicLease? = null
    private var reading = false
    private val captions=mutableMapOf<String,String>()
    private val completed=mutableSetOf<String>()
    private fun held()=playback.busy || soundPlaying() || System.nanoTime()<until
    private fun emit(what:String,text:String="") {
        if (!closed) post(JSONObject().put("event",what).put("text",text))
    }
    private fun deliver(id:String,words:String) {
        val text=words.trim().take(4000)
        if (text.isEmpty() || !completed.add(id)) return
        if (completed.size>100) completed.remove(completed.first())
        silence.reply(text)
        playback.enqueue(text)
    }
    @Synchronized private fun event(e:VoiceCallEvent) {
        if (closed) return
        when(e) {
            VoiceCallEvent.Ready -> emit("ready")
            is VoiceCallEvent.WorkingChanged -> if(e.working)emit("thinking")
            is VoiceCallEvent.ResponseStarted -> {
                val id=e.responseId.orEmpty()
                completed.remove(id);captions[id]=""
            }
            is VoiceCallEvent.TranscriptDelta -> {
                val id=e.responseId.orEmpty()
                if(id in completed) return
                val text=(captions[id].orEmpty()+e.text).take(4000)
                captions[id]=text
                emit("caption",text)
            }
            is VoiceCallEvent.TranscriptDone -> {
                val id=e.responseId.orEmpty()
                val prior=captions.remove(id)
                deliver(id,e.text.ifBlank { prior.orEmpty() })
            }
            is VoiceCallEvent.ResponseDone -> {
                val id=e.responseId.orEmpty()
                val rest=captions.remove(id)
                if (e.status==null || e.status=="completed") deliver(id,rest.orEmpty())
            }
            else -> Unit
        }
    }
    fun played() {
        until=System.nanoTime()+350_000_000L
        playback.complete()
    }
    @Synchronized fun interrupt() {
        completed.addAll(captions.keys)
        generation++
        captions.clear()
        playback.clear()
        suppressCue(350)
        scope.launch { runCatching { live?.bargeIn() } }
    }
    fun suppressCue(ms: Long) {
        until = maxOf(until, System.nanoTime() + ms * 1_000_000L)
    }

    // Do not race AudioRecord.read or wait for the remote hangup on the UI thread.
    private fun releaseMic() = synchronized(captureLock) {
        if (!reading) {
            try { mic?.close() } finally {
                mic = null
                lease?.close()
                lease = null
            }
        }
    }

    fun end() {
        closed = true
        live?.requestHangup("user_hangup")
        scope.launch { releaseMic() }
    }

    private suspend fun readFrame(): ByteArray? {
        synchronized(captureLock) {
            if (closed) return null
            reading = true
        }
        try {
            if (mic == null) {
                lease = MicLease.acquire() ?: throw IOException("Microphone busy")
                if (closed) return null
                mic = AndroidMic24kCapture(48000)
            }
            if (closed) return null
            val reader = checkNotNull(mic)
            val raw=reader.nextFrame()
            if (closed) return null
            if (held()) {
                raw.fill(0)
                // Pause the timer without resetting the longer wait after a question.
                if (playback.busy || soundPlaying()) silence.expired(busy = true)
            }
            return raw
        } finally {
            synchronized(captureLock) {
                reading = false
                if (closed) releaseMic()
            }
        }
    }

    suspend fun run(standby: CallStandby, owner: String, vm:String,device:String,thread:String?,minutes:Int,
                    video: VideoH264Sink?, failedEnd: (String, ByteArray) -> Unit) {
        standby.use(owner, vm) { link ->
            if (closed) return@use
            val current: RealtimeCall = if (video != null) {
                RealtimeVideoCall(link, device, video, threadId = thread, silenceTimer = silence,
                    overallTimeoutSec = minutes * 60.0, onRemoteCleanupFailed = failedEnd, onEvent = ::videoEvent)
            } else {
                RealtimeVoiceCall(link,device,silenceTimer=silence,threadId=thread,screen=true,
                    halfDuplex=true,overallTimeoutSec=minutes*60.0,timezone=TimeZone.getDefault().id,onRemoteCleanupFailed=failedEnd,onEvent=::event)
            }
            live = current
            if (closed) { live = null; return@use }
            val sink=object:VoicePcmSink {
                override val queueCapacityBytes=RealtimeVoiceCall.FRAME_BYTES*8
                override val queuedBytes=0
                override fun writePcm(pcm:ByteArray)=0
                override fun flushPcm()=0
            }
            // Drain the mic even during synthesis so delayed echo is never sent as the next turn.
            val input=object:VoicePcmSource {
                override val realtime=true
                override suspend fun nextFrame(): ByteArray? = readFrame()
            }
            try {
                if (video == null) current.run(input, sink, true)
                else AndroidPcm24kTrack(48000).use { current.run(input, it, true) }
            }
            finally { closed=true;live=null;releaseMic() }
        }
    }
}
