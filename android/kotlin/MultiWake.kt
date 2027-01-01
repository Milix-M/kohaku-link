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
        if (line in listOf("ねえこはく", "ねぇこはく", "ねえ琥珀", "ねぇ琥珀")) return true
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
    fun distance(a: FloatArray, b: FloatArray, limit: Double = Double.POSITIVE_INFINITY): Double {
        var prev = DoubleArray(73) { Double.POSITIVE_INFINITY }
        var row = prev.copyOf()
        prev[0] = 0.0
        for (i in 1..72) {
            row.fill(Double.POSITIVE_INFINITY)
            var minimum = Double.POSITIVE_INFINITY
            for (j in max(1,i-13)..min(72,i+13)) {
                var sum = 0.0
                for (k in 0..13) {
                    val d = a[(i-1)*14+k] - b[(j-1)*14+k]
                    sum += d*d
                }
                row[j] = sum + minOf(prev[j-1], prev[j]+0.08, row[j-1]+0.08)
                minimum = min(minimum, row[j])
            }
            // All remaining costs are nonnegative. No path can beat this template's best match.
            if (minimum >= limit * 72) return Double.POSITIVE_INFINITY
            val swap = prev; prev = row; row = swap
        }
        return prev[72]/72
    }
}

/** Distances are lower for closer matches. Never let a near miss raise the CNN score. */
internal class WakeMatch {
    var muse = Double.POSITIVE_INFINITY
    var similar = Double.POSITIVE_INFINITY
    var character = Double.POSITIVE_INFINITY
    var kohaku = Double.POSITIVE_INFINITY

    fun accept(museScore: Double, threshold: Double, kohakuScore: Double): String? {
        val cutoff = .255 - (threshold - 1) * .009
        val distinct = muse + .025 < similar
        // The Japanese classifier also fires on unrelated sounds. Require acoustic
        // support for it, or let exact local transcription decide below.
        if (distinct && museScore >= 5 + (threshold - 1) * .55 && muse < .95 - (threshold - 1) * .025)
            return "hey_muse_ja"
        if (character < .29 - (threshold - 1) * .006 && character < muse) return "hey_name"
        if (distinct && muse < cutoff) return "hey_muse_ja"
        if (kohaku < cutoff * .8) return "kohaku"
        // Near the selected line, reject unrelated words even if the CNN just passed.
        val support = if (kohakuScore >= 4.0) .8 else cutoff * 1.6
        if (kohakuScore >= threshold && kohaku < support) return "kohaku"
        return null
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
        private enum class Kind { MUSE, SIMILAR, CHARACTER, KOHAKU }
        private data class Reference(val kind: Kind, val name: String, val features: FloatArray)
        @Volatile private var references = listOf<Reference>()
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
                    val next = mutableListOf<Reference>()
                    fun add(kind: Kind, phrase: String, voice: Int, name: String = "") {
                        if (requested != key) return
                        val raw = LocalSpeech.speak(app.assets, phrase, voice) ?: return
                        val pcm = FloatArray(raw.size*2/3) { raw[it*3/2] / 32768f }
                        model.features(pcm)?.let { next.add(Reference(kind, name, it)) }
                        model.noiseReference(pcm)?.let { next.add(Reference(kind, name, it)) }
                    }
                    for (voice in listOf(1, 0, 3, 2, 4)) {
                        // Publish similar-sounding counterexamples together with the first positives.
                        if (voice <= 1) {
                            add(Kind.SIMILAR, "ヘイ、ニュース", voice)
                            add(Kind.SIMILAR, "はい、ニュース", voice)
                        }
                        for (pause in listOf("、", "")) {
                            if (requested != key) return@execute
                            val prefix = "ヘイ" + pause
                            add(Kind.MUSE, prefix + "ミューズ", voice)
                            for (name in names) add(Kind.CHARACTER, prefix + name, voice, name)
                            add(Kind.KOHAKU, "ねえ" + pause + "こはく", voice)
                            if (requested == key) references = next.toList()
                        }
                    }
                    // Keep the initial templates available while adding emphatic intonation.
                    for (voice in listOf(1, 0)) {
                        add(Kind.MUSE, "ヘイ、ミューズ！", voice)
                        if (requested == key) references = next.toList()
                    }
                } finally { if (requested == key) building = false }
            }
        }
    }
    private val app = context.applicationContext
    private val family = FamilyWake.detector(app)
    private val legacy = WakeModels.load(app)
    private val muse = WakeModels.load(app, "wake-muse.json")
    private var native = runCatching { WakeWordDetector() }.getOrNull()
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
        family?.reset()
        candidate = null
        legacy.reset()
        runCatching { native?.reset() }
    }

    override fun close() {
        reset()
        family?.close()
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
            return runner.feed16k(frame, frame.size)
        } catch (_: Exception) {
            runner.close()
            native = null
            sdkAvailable = false
            return false
        }
    }

    override fun feed(frame: ShortArray, threshold: Double): Double {
        val custom = family ?: return feedStandard(frame, threshold)
        dirty = true
        if (!custom.detect(frame)) return Double.NEGATIVE_INFINITY
        lastHit = "custom"
        lastHitMs = SystemClock.elapsedRealtime()
        return threshold + 1.0
    }

    fun feedStandard(frame: ShortArray, threshold: Double, test: Boolean = false): Double {
        dirty = true
        fun hit(kind: String): Double {
            if (!test) {
                lastHit = kind
                lastHitMs = SystemClock.elapsedRealtime()
            }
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
        // Low-confidence scores, especially after boosting distant speech, need a
        // matching phrase as well. A clear match still takes the original fast path.
        val templates = references
        val margin = if (templates.isEmpty()) 0.0 else 1.0
        if (score >= maxOf(4.0, threshold + margin)) { hit("kohaku"); return score }
        val museScore = muse.classify(features)
        val currentNames = names(app)
        val match = WakeMatch()
        for (ref in templates) {
            fun closer(best: Double) = min(best, WakeNames.distance(features, ref.features, best))
            when (ref.kind) {
                Kind.MUSE -> match.muse = closer(match.muse)
                Kind.SIMILAR -> match.similar = closer(match.similar)
                Kind.KOHAKU -> match.kohaku = closer(match.kohaku)
                Kind.CHARACTER -> if (ref.name in currentNames) match.character = closer(match.character)
            }
        }
        match.accept(museScore, threshold, score)?.let { return hit(it) }
        val best = minOf(match.character, match.muse, match.kohaku)
        if (pcm.size in 8800..40000 && (!best.isFinite() || best < 1.4 - (threshold-1)*.04)
            && inFlight.compareAndSet(false, true)) {
            val token = epoch
            decodingEpoch = token
            decode.execute {
                try {
                    val padded = ShortArray(pcm.size + 4000)
                    for (i in pcm.indices) padded[i+1800] = (pcm[i] * 32768).toInt().toShort()
                    var heard = LocalSpeech.transcribe(app.assets, padded).orEmpty()
                    // A second pass without leading silence helps with a separated "Hey, <name>".
                    if (token == epoch && match.character == best && best < 1.03 &&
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
        // Both microphone loops compare the return value directly with threshold.
        return if (score < threshold) score else Double.NEGATIVE_INFINITY
    }
}
