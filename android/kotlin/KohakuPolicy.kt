package jp.kohaku.roomlink

import java.text.Normalizer

/** Shared policy: sentence splitting (<=50 chars for Echo) and local hardware/status commands. */
internal object KohakuPolicy {
    private val controls = Regex("[\\x00-\\x08\\x0b-\\x1f]")
    private val links = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
    private val markdown = Regex("[`*_#]")
    private fun cleanSpeech(text: String) = text.replace(controls, " ")
        .replace(links, "リンク").replace(markdown, "").trim()

    // The SDK's last token can be half a word, number, URL, or UTF-16 pair.
    // A short natural phrase can be synthesized without waiting for the rest.
    fun firstPhrase(partial: String): String? {
        val text = cleanSpeech(partial)
        var letters = 0
        var i = 0
        for (length in 1..28) {
            if (i >= text.length) break
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (Character.isLetterOrDigit(cp)) letters++
            if (letters < 2 || cp > Char.MAX_VALUE.code) continue
            val ch = cp.toChar()
            val numericComma = ch in ",，" && text[i - 2].isDigit()
            if (ch in "。！？!?" || (length >= 7 && !numericComma && ch in "、,，") ||
                (length >= 12 && ch.isWhitespace())) return text.substring(0, i).trimEnd()
        }
        return null
    }

    /** Keep the authoritative ending, including edits to any not-yet-spoken text. */
    fun remainingSpeech(first: String, full: String): List<String> {
        val clean = cleanSpeech(full)
        val stem = first.trimEnd { it in "。！？!?、,，" }
        val rest = when {
            clean.startsWith(first) -> clean.drop(first.length)
            clean.startsWith(stem) -> clean.drop(stem.length)
            // A corrected opening must be read as corrected, never sliced mid-word.
            else -> clean
        }
        return splitSpeech(rest.trimStart { it.isWhitespace() || it in "。！？!?、,，" })
    }

    // 20 ms microphone frames. Keep the longer pause for hesitant or very short utterances.
    fun endpointFrames(voiced: Int, longestPause: Int): Int =
        if (voiced >= 18 && longestPause < 18) 30 else 46

    fun sentences(text: String): List<String> = splitSpeech(cleanSpeech(text))

    private fun splitSpeech(clean: String): List<String> {
        if (clean.isEmpty()) return emptyList()
        val result = ArrayList<String>()
        val block = StringBuilder()
        var cpCount = 0
        var i = 0
        while (i < clean.length) {
            val cp = clean.codePointAt(i)
            val charCount = Character.charCount(cp)
            val ch = clean.substring(i, i + charCount)
            i += charCount
            block.append(ch)
            cpCount++
            val isEnd = ch.length == 1 && "。！？!?\n".indexOf(ch[0]) >= 0
            // Use the same short opening for non-streamed replies. Keep thousands separators intact.
            val isComma = ch.length == 1 && (ch == "、" || ch == " " ||
                ((ch == "," || ch == "，") && (i < 2 || !clean[i - 2].isDigit())))
            val first = result.isEmpty()
            val minEnd = if (first) 6 else 14
            val minComma = if (!first) 30 else if (ch == " ") 12 else 7
            val hardMax = if (first) 28 else 50
            if (cpCount >= hardMax || (cpCount >= minEnd && isEnd) || (cpCount >= minComma && isComma)) {
                val s = block.toString().trim()
                if (s.isNotEmpty()) result.add(s)
                block.setLength(0)
                cpCount = 0
            }
        }
        val tail = block.toString().trim()
        if (tail.isNotEmpty()) result.add(tail)
        return result
    }

    fun isMuseCallRequest(line: String): Boolean {
        return Regex("^(?:ミューズ|みゅーず|Muse)[、,　 ]*(?:と(?:通話|電話)(?:して|する|を開始)?|に(?:電話|接続)(?:して)?)[。！？!?]*$", RegexOption.IGNORE_CASE)
            .matches(line.trim())
    }

    fun isEndRequest(line: String): Boolean {
        return Regex("^(またね|待機に戻って|会話終了|もういいよ|さようなら)[。！]*$").matches(line.trim())
    }

    private fun parseJpNumber(s: String): Int? {
        s.toIntOrNull()?.let { return it }
        if (Regex("^(一)?百$").matches(s)) return 100
        val digits = "零一二三四五六七八九"
        if (Regex("^[一二三四五六七八九]?十[一二三四五六七八九]?$").matches(s)) {
            val parts = s.split("十")
            val tens = if (parts[0].isEmpty()) 1 else digits.indexOf(parts[0][0])
            val ones = if (parts[1].isEmpty()) 0 else digits.indexOf(parts[1][0])
            if (tens >= 0 && ones >= 0) return tens * 10 + ones
        }
        if (s.length == 1) {
            val d = digits.indexOf(s[0])
            if (d >= 0) return d
        }
        return null
    }

    sealed class LocalAction {
        data class SetVolume(val percent: Int) : LocalAction()
        data class DeltaVolume(val delta: Int) : LocalAction()
        object Time : LocalAction()
        object Volume : LocalAction()
        object Brightness : LocalAction()
        object Health : LocalAction()
        object Mic : LocalAction()
        object Ram : LocalAction()
        object Network : LocalAction()
        data class Invalid(val message: String) : LocalAction()
    }

    fun parseLocalAction(raw: String): LocalAction? {
        val text = Normalizer.normalize(raw, Normalizer.Form.NFKC)
            .replace(Regex("[\\s、,。!？?]"), "")
            .replace(Regex("^(?:ね[ぇえー]*)?こはく"), "")
            .replace(Regex("(?:お願い(?:します)?|ください|下さい|ちょうだい|くれる|ですか|だよ|ね)$"), "")
            .replace(Regex("^おんりょう"), "音量")
            .replace(Regex("^ボリュウム"), "ボリューム")
            .replace(Regex("ぱーせんと|パーセント|パーセントー"), "%")
        if (Regex("^(?:今)?何時|今の時間|時刻").containsMatchIn(text)) return LocalAction.Time
        if (Regex("^(?:今の?)?(?:本体|端末|こはく|システム)(?:の)?(?:調子|状態|ステータス|稼働状況)(?:は|を?教えて|どう|はどう|を?確認)?$").matches(text)) return LocalAction.Health
        if (Regex("^(?:今の?)?(?:マイク|呼びかけ)(?:の状態|は|使える|は使える|はオン|はオフ|聞こえる|は聞こえる|の状態は|の状態を教えて)$").matches(text)) return LocalAction.Mic
        if (Regex("^(?:今の?)?(?:メモリ|メモリー)(?:の空き|残り|の残り|は|の空きは|はあとどれくらい)?$").matches(text)) return LocalAction.Ram
        if (Regex("^(?:今の?)?(?:ネット|インターネット|Wi-Fi|ワイファイ)(?:の状態|は|に?つながってる|に?繋がってる|は使える|はつながってる)$").matches(text)) return LocalAction.Network
        if (Regex("^(?:今の?)?(?:画面の?)?明るさ(?:は|を教えて|は何%|は何パーセント)?$").matches(text)) return LocalAction.Brightness
        if (Regex("^(?:今の?)?(?:音量|ボリューム)(?:は|を教えて|は何%|は何パーセント)?$").matches(text)) return LocalAction.Volume
        if (Regex("^(?:画面の?)?(?:自動調光|明るさの?自動調整)を?(?:オン|有効|つけて|付けて|オフ|無効|切って|止めて)(?:にして)?$").matches(text) ||
            Regex("^(?:画面の?)?明るさを?自動にして$").matches(text) ||
            Regex("^(?:画面|明るさ)を?(?:もう)?(?:少し)?(?:明るく|暗く)(?:して)?$").matches(text)) {
            return brightnessSettings
        }
        if (Regex("^(?:音|音量|ボリューム)(?:を)?(?:もう)?(?:少し)?(小さく|大きく|上げて|下げて)(?:して)?$").matches(text)) {
            return LocalAction.DeltaVolume(if (Regex("小さく|下げて").containsMatchIn(text)) -10 else 10)
        }
        val m = Regex("^(?:(?:端末|本体|メディア)の?)?(音量|ボリューム|音|画面の?明るさ|画面|明るさ|輝度)(?:を|は)?([-+.\\d一二三四五六七八九十百零]+)%?(?:に|にして|にする|に設定して|に変更して|で|にセットして)?$")
            .matchEntire(text)
        if (m == null) {
            if (Regex("^([\\d一二三四五六七八九十百零]+)%(?:に|にして|にする|に設定して|に変更して|にセットして)$").matches(text)) {
                return LocalAction.Invalid("音量を変えるときは、最初に音量と言ってね。")
            }
            return null
        }
        val n = parseJpNumber(m.groupValues[2])
        if (n == null || n !in 0..100) return LocalAction.Invalid("0から100の間で指定してね。")
        return if (Regex("音|ボリューム").containsMatchIn(m.groupValues[1])) LocalAction.SetVolume(n) else brightnessSettings
    }

    private val brightnessSettings = LocalAction.Invalid("画面の明るさはAndroidの設定で変えてね。")
}
