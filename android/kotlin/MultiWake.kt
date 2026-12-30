package jp.kohaku.roomlink

import android.content.Context
import android.os.SystemClock
import jp.nuits.muse.wakeword.WakeWordDetector
import java.text.Normalizer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.*

internal object WakeNames {
    private val noise = Regex("[^a-z0-9ぁ-ん一-龯ー]")
    fun normalize(text: String) = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase()
        .map { if (it in 'ァ'..'ヶ') it - 96 else it }.joinToString("").replace(noise, "")
        .replace("ー","")
    fun matches(text: String, names: List<String>): Boolean {
        val line = normalize(text)
        val prefix = listOf("hey", "へい", "へえ", "へぃ", "へ").firstOrNull { line.startsWith(it) } ?: return false
        val name = line.removePrefix(prefix)
        if (prefix == "へ" && name.length < 3) return false
        return name.isNotEmpty() && (name == "muse" || name == "みゅず" || names.any { name == normalize(it) })
    }

    fun reading(value: String): String {
        val v = value.trim()
        require(v.length <= 32 && v.all { it.isLetterOrDigit() || it in "ー ・" })
        require(v.isEmpty() || normalize(v).isNotEmpty())
        return v
    }

    // Banded alignment of short utterances, using the same 72 x 14 features as the Kohaku detector.
    fun distance(a: FloatArray, b: FloatArray): Double {
        var prev = DoubleArray(73) { Double.POSITIVE_INFINITY }
        var row = prev.copyOf()
        prev[0] = 0.0
        for (i in 1..72) {
            row.fill(Double.POSITIVE_INFINITY)
            for (j in max(1,i-13)..min(72,i+13)) {
                var sum = 0.0
                for (k in 0..13) {
                    val d = a[(i-1)*14+k] - b[(j-1)*14+k]
                    sum += d*d
                }
                row[j] = sum + minOf(prev[j-1], prev[j]+0.08, row[j-1]+0.08)
            }
            val swap = prev; prev = row; row = swap
        }
        return prev[72]/72
    }
}

/** Single microphone, three wake paths. Only local synthetic reference features are cached. */
internal class MultiWake(context: Context) : WakeStream {
    companion object {
        private val build = Executors.newSingleThreadExecutor()
        private val decode = Executors.newSingleThreadExecutor()
        private val inFlight = AtomicBoolean()
        @Volatile private var requested = ""
        @Volatile var building = false
        @Volatile private var references = listOf<Pair<String,FloatArray>>()
        @Volatile var sdkAvailable = false
        @Volatile var lastHit = ""
        @Volatile var lastHitMs = 0L
        fun names(c: Context): List<String> {
            val p = c.getSharedPreferences("museOptions", Context.MODE_PRIVATE)
            return listOfNotNull(p.getString("character", null), WakeService.prefs(c).getString("wakeReading", null))
                .map { it.trim() }.filter { WakeNames.normalize(it).isNotEmpty() }.distinct()
        }
        @Synchronized fun refresh(c: Context) {
            val app = c.applicationContext
            val names = names(app)
            val key = "muse|" + names.joinToString("|")
            if (requested == key) return
            references = emptyList()
            requested = key
            building = true
            build.execute {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                try {
                    val model = WakeModels.load(app)
                    val next = mutableListOf<Pair<String,FloatArray>>()
                    for (voice in listOf(1, 0, 3, 2, 4)) for (prefix in listOf("ヘイ、", "ヘイ")) {
                        for (name in (names + "ミューズ").distinct()) {
                            if (requested != key) return@execute
                            val raw = LocalSpeech.speak(app.assets, prefix + name, voice) ?: continue
                            val pcm = FloatArray(raw.size*2/3) { raw[it*3/2] / 32768f }
                            model.features(pcm)?.let { next.add(name to it) }
                            if (requested == key) references = next.toList()
                        }
                    }
                } finally { if (requested == key) building = false }
            }
        }
    }
    private val app = context.applicationContext
    private val legacy = WakeModels.load(app)
    private val muse = WakeModels.load(app, "wake-muse.json")
    private var native = runCatching { WakeWordDetector() }.getOrNull()
    private val up = ShortArray(480)
    private var previous = 0
    private var dirty = false
    private var candidate: FloatArray? = null
    @Volatile private var epoch = 0
    @Volatile private var result = -1
    @Volatile private var resultNames = emptyList<String>()
    @Volatile private var decodingEpoch = -1
    val decoding get() = decodingEpoch == epoch
    private var configured = Double.NaN
    init {
        sdkAvailable = native != null
        legacy.onCandidate = java.util.function.Consumer { candidate = it }
        refresh(app)
    }

    override fun reset() {
        if (!dirty) return
        dirty = false
        epoch++
        result = -1
        previous = 0
        candidate = null
        legacy.reset()
        runCatching { native?.reset() }
    }

    override fun close() {
        reset()
        native?.close()
        native = null
    }

    private fun sdk(frame: ShortArray, threshold: Double): Boolean {
        val runner = native ?: return false
        try {
            if (configured != threshold) {
                runner.resetWithThreshold((0.96 + (threshold-1)*0.004).coerceIn(.94,.99).toFloat())
                configured = threshold
            }
            // Phase-continuous linear interpolation from 16 kHz to the SDK's 24 kHz input.
            var p = 0
            for (i in frame.indices step 2) {
                val a = frame[i].toInt()
                val b = frame[i+1].toInt()
                up[p++] = ((previous+2*a)/3).toShort()
                up[p++] = ((2*a+b)/3).toShort()
                up[p++] = b.toShort()
                previous = b
            }
            return runner.feed24k(up)
        } catch (_: Exception) {
            runner.close()
            native = null
            sdkAvailable = false
            return false
        }
    }

    override fun feed(frame: ShortArray, threshold: Double): Double {
        dirty = true
        fun hit(kind: String): Double {
            lastHit = kind
            lastHitMs = SystemClock.elapsedRealtime()
            return threshold + 1.0
        }
        if (sdk(frame, threshold)) return hit("hey_muse")
        if (result == epoch) {
            result = -1
            if (resultNames == names(app)) return hit("hey_asr")
        }
        val score = legacy.feed(frame)
        val pcm = candidate ?: return score
        candidate = null
        val features = legacy.candidate ?: return score
        legacy.candidate = null
        if (score >= threshold) { hit("kohaku"); return score }
        val museScore = muse.classify(features)
        if (museScore >= 5 + (threshold-1)*.55) return hit("hey_muse_ja")
        val currentNames = names(app)
        val best = references.asSequence().filter { it.first == "ミューズ" || it.first in currentNames }
            .map { it.first to WakeNames.distance(features, it.second) }.minByOrNull { it.second }
        val cutoff = (0.38 - (threshold-1)*0.014).coerceIn(.26,.44)
        if (best != null && best.second < cutoff)
            return hit(if (best.first == "ミューズ") "hey_muse_ja" else "hey_name")
        if (pcm.size in 8800..40000 && (best == null || best.second < 1.4 - (threshold-1)*.04)
            && inFlight.compareAndSet(false, true)) {
            val token = epoch
            decodingEpoch = token
            decode.execute {
                try {
                    val padded = ShortArray(pcm.size + 4000)
                    for (i in pcm.indices) padded[i+1800] = (pcm[i] * 32768).toInt().toShort()
                    var heard = LocalSpeech.transcribe(app.assets, padded).orEmpty()
                    // A second pass without leading silence helps with a separated "Hey, <name>".
                    if (token == epoch && best != null && best.first in currentNames && best.second < 1.03 &&
                        !WakeNames.matches(heard, currentNames)) {
                        val start = pcm.indexOfFirst { abs(it) >= .012f }
                        val end = pcm.indexOfLast { abs(it) >= .012f }
                        if (start >= 0 && end > start) {
                            val clip = padded.copyOfRange(1800 + start - 500, 1800 + end + 1000)
                            heard = LocalSpeech.transcribe(app.assets, clip).orEmpty()
                        }
                    }
                    if (token == epoch && names(app) == currentNames && WakeNames.matches(heard, currentNames)) {
                        resultNames = currentNames
                        result = token
                    }
                } finally { decodingEpoch = -1; inFlight.set(false) }
            }
        }
        return score
    }
}
