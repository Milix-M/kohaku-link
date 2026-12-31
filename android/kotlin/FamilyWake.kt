package jp.kohaku.roomlink

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import jp.nuits.echomuse.customwake.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One process-wide, local-only profile store. No raw audio, speaker names or keys go to Muse. */
internal object FamilyWake {
    @Volatile private var loaded: WakeEngine? = null
    val activeName: String? get() = loaded?.state?.value?.activeProfile?.name
    private val training = Mutex()

    @Synchronized fun engine(context: Context): WakeEngine {
        loaded?.let { return it }
        // A process killed mid-training may have left an unconfirmed feature-only draft.
        draftFile(context).delete()
        File(context.noBackupFilesDir, "family-draft.json.new").delete()
        return WakeEngine(context.applicationContext).also { loaded = it }
    }

    private fun draftFile(context: Context) = File(context.noBackupFilesDir, "family-draft.json")

    fun addSpeaker(lib: WakeLibrary, speaker: SpeakerDraft): WakeLibrary {
        require(lib.householdSounds.size >= MIN_HOUSEHOLD_SOUNDS)
        require(GuidedEnrollment.remainingGuidedClips(speaker) == 0)
        return lib.update(lib.profiles.single().number) { it.addSpeaker(speaker) }
    }

    fun addFalseTrigger(lib: WakeLibrary, clip: String): WakeLibrary =
        lib.update(lib.profiles.single().number) { profile ->
            profile.copy(similarPhrases = (profile.similarPhrases + clip).takeLast(MAX_NEGATIVE_CLIPS))
        }

    fun removeSpeaker(lib: WakeLibrary, number: Int): WakeLibrary {
        val profile = lib.profiles.single()
        require(profile.speakers.any { it.number == number })
        if (profile.speakers.size == 1) return WakeLibrary()
        // Never reuse a model that was trained on the removed person's features.
        return lib.select(null).update(profile.number) { it.removeSpeaker(number).copy(model = null) }
    }

    /** The trainer accepts a WakeStore. Stage only features, never the live store or raw PCM. */
    suspend fun train(context: Context, draft: WakeLibrary, progress: (Int) -> Unit): TrainedCandidate =
        withContext(Dispatchers.Default) {
            training.withLock {
                val file = draftFile(context)
                try {
                    WakeEngine(context.applicationContext, file).use { staged ->
                        staged.updateLibrary { draft }
                        file.delete()
                        staged.trainOnDevice(draft.profiles.single().number, onProgress = progress)
                    }
                } finally {
                    file.delete()
                }
            }
        }

    // Never fall back to a different phrase when the selected profile cannot be read.
    fun detector(context: Context): Detector? {
        val engine = engine(context)
        val state = engine.state.value
        if (state.activeProfile == null && !state.loadFailed) return null
        return Detector(engine, state.activeProfile)
    }

    class Detector(private val engine: WakeEngine, private val profile: WakeProfile?) {
        private val bytes = ByteArray(WakeDetector.FRAME * 2)
        private val pcm = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        private var session: CustomWakeAudioSession? = null

        fun detect(frame: ShortArray): Boolean {
            val current = profile ?: return false
            val input = session ?: engine.createAudioSession().also {
                session = it
                it.selectModel(current.model, current.threshold)
            }
            pcm.clear()
            pcm.put(frame)
            return input.feedPcm(bytes, 16000, bytes).detected
        }

        fun reset() {
            bytes.fill(0)
            session?.reset()
        }
        fun close() = session?.close()
    }

    /** Same 16 kHz input as standby. This exclusive session never forwards hits to the call path. */
    suspend fun <T> record(a: Main, engine: WakeEngine, work: suspend () -> T): T = coroutineScope {
        val ready = CompletableDeferred<Unit>()
        val audio = launch(Dispatchers.IO) {
            val lease = checkNotNull(MicLease.acquire())
            lease.use {
                ensureActive()
                check(a.foreground && !WakeService.muted(a))
                val mono = AudioFormat.CHANNEL_IN_MONO
                val format = AudioFormat.ENCODING_PCM_16BIT
                val size = AudioRecord.getMinBufferSize(16000, mono, format)
                check(size > 0)
                val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    16000, mono, format, maxOf(6400, size * 2))
                val frame = ByteArray(WakeDetector.FRAME * 2)
                try {
                    check(mic.state == AudioRecord.STATE_INITIALIZED)
                    ensureActive()
                    check(a.foreground && !WakeService.muted(a))
                    mic.startRecording()
                    check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                    engine.createAudioSession().use { session ->
                        ready.complete(Unit)
                        while (isActive) {
                            val count = mic.read(frame, 0, frame.size, AudioRecord.READ_BLOCKING)
                            ensureActive()
                            check(count == frame.size && a.foreground && !WakeService.muted(a))
                            val now = SystemClock.elapsedRealtime()
                            session.feedPcm(frame, 16000, frame, now - 20, now, now)
                            frame.fill(0)
                        }
                    }
                } finally {
                    frame.fill(0)
                    runCatching { mic.stop() }
                    mic.release()
                }
            }
        }
        try {
            ready.await()
            work()
        } finally {
            engine.clearActiveSessionState()
            audio.cancel()
            withContext(NonCancellable + Dispatchers.IO) {
                audio.join()
                engine.releaseAugmentResources()
            }
        }
    }
}
