package jp.kohaku.roomlink

import jp.nuits.muse.audio.AndroidMic24kCapture
import jp.nuits.muse.protocol.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

/** Muse hears the live mic. Only Kohaku speaks: feed the final transcript to local TTS. */
internal class MuseCall(private val scope: CoroutineScope,private val post:(JSONObject)->Unit) {
    private val silence = CallSilenceTimer { if (!held()) emit("count",it.toString()) }
    private val pending=AtomicInteger()
    @Volatile private var until=0L
    @Volatile private var closed=false
    @Volatile private var live:RealtimeVoiceCall?=null
    @Volatile private var mic:AndroidMic24kCapture?=null
    private val captions=mutableMapOf<String,String>()
    private val completed=mutableSetOf<String>()
    private fun held()=pending.get()>0 || System.nanoTime()<until
    private fun emit(what:String,text:String="") {
        if (!closed) post(JSONObject().put("event",what).put("text",text))
    }
    private fun deliver(id:String,words:String) {
        val text=words.trim().take(4000)
        if (text.isEmpty() || !completed.add(id)) return
        if (completed.size>100) completed.remove(completed.first())
        silence.reply(text)
        pending.incrementAndGet()
        emit("say",text)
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
        pending.updateAndGet { maxOf(0,it-1) }
    }
    @Synchronized fun interrupt() {
        completed.addAll(captions.keys)
        captions.clear();pending.set(0);played()
        scope.launch { runCatching { live?.bargeIn() } }
    }
    fun end() {
        closed=true
        live?.requestHangup("user_hangup")
    }
    suspend fun run(store:GadgetStateStore,vm:String,device:String,thread:String,minutes:Int) {
        store.withCallSession(vm) { link ->
            val current=RealtimeVoiceCall(link,device,silenceTimer=silence,threadId=thread,screen=true,
                halfDuplex=true,overallTimeoutSec=minutes*60.0,timezone=TimeZone.getDefault().id,onEvent=::event)
            live=current
            if (closed) return@withCallSession
            val sink=object:VoicePcmSink {
                override val queueCapacityBytes=RealtimeVoiceCall.FRAME_BYTES*8
                override val queuedBytes=0
                override fun writePcm(pcm:ByteArray)=0
                override fun flushPcm()=0
            }
            // Drain the mic even during synthesis so delayed echo is never sent as the next turn.
            val input=object:VoicePcmSource {
                override val realtime=true
                override suspend fun nextFrame():ByteArray? {
                    if (closed) return null
                    val reader=mic ?: AndroidMic24kCapture(48000).also { mic=it }
                    val raw=reader.nextFrame()
                    if (closed || held()) { raw.fill(0);silence.speech() }
                    return raw
                }
            }
            try { current.run(input,sink,true) }
            finally { closed=true;live=null;mic?.close();mic=null }
        }
    }
}
