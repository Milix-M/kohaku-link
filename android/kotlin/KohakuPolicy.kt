package jp.kohaku.roomlink

import java.text.Normalizer

/** Shared policy: sentence splitting (<=62 chars for Echo), pose mapping (no sleepy/doze), local commands. */
internal object KohakuPolicy {
    data class Pose(val expression: String, val gesture: String)

    fun sentences(text: String): List<String> {
        val clean = text
            .replace(Regex("[\\x00-\\x08\\x0b-\\x1f]"), " ")
            .replace(Regex("https?://\\S+", RegexOption.IGNORE_CASE), "リンク")
            .replace(Regex("[`*_#]"), "")
            .trim()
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
            val isComma = ch.length == 1 && "、,， ".indexOf(ch[0]) >= 0
            val first = result.isEmpty()
            val minEnd = if (first) 6 else 14
            val minComma = if (first) 12 else 30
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

    fun pose(text: String): Pose = when {
        Regex("大丈夫かな|心配|残念|ごめん|つらい|無理しない|困った").containsMatchIn(text) -> Pose("worried", "tilt")
        Regex("できたよ|完了|スタート|設定し|始めた|追加した").containsMatchIn(text) -> Pose("proud", "nod")
        Regex("ありがとう|おはよう|おかえり|よろしく").containsMatchIn(text) -> Pose("smile", "bow")
        Regex("おめでとう|やった[！!]|嬉しい|うれしい").containsMatchIn(text) -> Pose("smile", "cheer")
        Regex("すごい|びっくり|まさか").containsMatchIn(text) -> Pose("surprised", "recoil")
        Regex("[？?]").containsMatchIn(text) -> Pose("thinking", "tilt")
        else -> Pose("neutral", "nod")
    }

    fun isMuseCallRequest(line: String): Boolean {
        return Regex("^(?:ミューズ|みゅーず|Muse)[、,　 ]*(?:と(?:通話|電話)(?:して|する|を開始)?|に(?:電話|接続)(?:して)?)[。！？!?]*$", RegexOption.IGNORE_CASE)
            .matches(line.trim())
    }

    fun isEndRequest(line: String): Boolean {
        return Regex("^(またね|待機に戻って|会話終了|もういいよ|さようなら)[。！]*$").matches(line.trim())
    }

    fun parseSwitchCommand(raw: String): Pair<String, Boolean>? {
        val text = Normalizer.normalize(raw, Normalizer.Form.NFKC).replace(Regex("[\\s、。,.!?！？]"), "")
        val m = Regex("^(?:部屋の|お部屋の)?(エアコン|照明|電気|ライト)を?(つけて|付けて|点けて|入れて|オン(?:にして)?|けして|消して|切って|止めて|オフ(?:にして)?)(?:ください|下さい|ね)?$")
            .matchEntire(text) ?: return null
        val device = if (m.groupValues[1] == "エアコン") "ac" else "light"
        val on = Regex("^(つ|付|点|入|オン)").containsMatchIn(m.groupValues[2])
        return device to on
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
        data class SetBrightness(val percent: Int) : LocalAction()
        data class DeltaBrightness(val delta: Int) : LocalAction()
        data class AutoLight(val enabled: Boolean) : LocalAction()
        data class StartTimer(val seconds: Int) : LocalAction()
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
        Regex("^(\\d+)(分|秒)(?:の)?タイマー").find(text)?.let {
            val n = it.groupValues[1].toIntOrNull() ?: return@let
            val sec = if (it.groupValues[2] == "分") n * 60 else n
            if (sec in 1..86400) return LocalAction.StartTimer(sec)
        }
        if (Regex("^(?:画面の?)?(?:自動調光|明るさの?自動調整)(?:を)?(?:オン|有効|つけて|付けて)(?:にして)?$").matches(text) ||
            Regex("^(?:画面の?)?明るさを?自動にして$").matches(text)) return LocalAction.AutoLight(true)
        if (Regex("^(?:画面の?)?(?:自動調光|明るさの?自動調整)(?:を)?(?:オフ|無効|切って|止めて)(?:にして)?$").matches(text)) return LocalAction.AutoLight(false)
        if (Regex("^(?:今の?)?(?:本体|端末|こはく|システム)(?:の)?(?:調子|状態|ステータス|稼働状況)(?:は|を?教えて|どう|はどう|を?確認)?$").matches(text)) return LocalAction.Health
        if (Regex("^(?:今の?)?(?:マイク|呼びかけ)(?:の状態|は|使える|は使える|はオン|はオフ|聞こえる|は聞こえる|の状態は|の状態を教えて)$").matches(text)) return LocalAction.Mic
        if (Regex("^(?:今の?)?(?:メモリ|メモリー)(?:の空き|残り|の残り|は|の空きは|はあとどれくらい)?$").matches(text)) return LocalAction.Ram
        if (Regex("^(?:今の?)?(?:ネット|インターネット|Wi-Fi|ワイファイ)(?:の状態|は|に?つながってる|に?繋がってる|は使える|はつながってる)$").matches(text)) return LocalAction.Network
        if (Regex("^(?:今の?)?(?:画面の?)?明るさ(?:は|を教えて|は何%|は何パーセント)?$").matches(text)) return LocalAction.Brightness
        if (Regex("^(?:今の?)?(?:音量|ボリューム)(?:は|を教えて|は何%|は何パーセント)?$").matches(text)) return LocalAction.Volume
        if (Regex("^(?:画面|明るさ)(?:を)?(?:もう)?(?:少し)?(明るく|暗く)(?:して)?$").matches(text)) {
            return LocalAction.DeltaBrightness(if (text.contains("暗く")) -15 else 15)
        }
        if (Regex("^(?:音|音量|ボリューム)(?:を)?(?:もう)?(?:少し)?(小さく|大きく|上げて|下げて)(?:して)?$").matches(text)) {
            return LocalAction.DeltaVolume(if (Regex("小さく|下げて").containsMatchIn(text)) -10 else 10)
        }
        val m = Regex("^(?:(?:端末|本体|メディア)の?)?(音量|ボリューム|音|画面の?明るさ|画面|明るさ|輝度)(?:を|は)?([-+.\\d一二三四五六七八九十百零]+)%?(?:に|にして|にする|に設定して|に変更して|で|にセットして)?$")
            .matchEntire(text)
        if (m == null) {
            if (Regex("^([\\d一二三四五六七八九十百零]+)%(?:に|にして|にする|に設定して|に変更して|にセットして)$").matches(text)) {
                return LocalAction.Invalid("音量か明るさを最初に言って、もう一度お願い。")
            }
            return null
        }
        val n = parseJpNumber(m.groupValues[2])
        if (n == null || n !in 0..100) return LocalAction.Invalid("0から100の間で指定してね。")
        return if (Regex("音|ボリューム").containsMatchIn(m.groupValues[1])) LocalAction.SetVolume(n) else LocalAction.SetBrightness(n)
    }
}
