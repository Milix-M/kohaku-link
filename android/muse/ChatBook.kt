package jp.kohaku.roomlink

import org.json.JSONArray
import org.json.JSONObject
import jp.nuits.muse.protocol.CommandFailure

/** Persist only local display names and confirmed thread IDs, never the conversation content. */
internal class ChatBook(encoded: String?, previous: String?, number: Int) {
    companion object {
        const val MAIN = "メイン"
        const val INTRO = "このチャットをこはく Link の会話に使います。"
    }
    private val entries = linkedMapOf<String, String>()
    init {
        val saved = runCatching { JSONArray(encoded ?: "[]") }.getOrElse { JSONArray() }
        for (i in 0 until saved.length()) {
            val entry = saved.optJSONObject(i) ?: continue
            val name = entry.optString("name")
            val id = entry.optString("id")
            if (name.isNotBlank() && id.isNotBlank() && name != MAIN) entries[name] = id
        }
        if (!previous.isNullOrBlank() && previous !in entries.values) entries[available(number)] = previous
    }

    private fun available(first: Int): String {
        var i = first
        while ("会話 $i" in entries) i++
        return "会話 $i"
    }
    fun proposed() = available(entries.size + 1)
    fun names() = listOf(MAIN) + entries.keys
    fun id(name: String): String? = when (name) {
        MAIN -> null
        else -> entries[name] ?: throw CommandFailure("not_found", "会話が見つかりません")
    }
    fun label(thread: String?) = if (thread == null) MAIN else entries.entries.firstOrNull { it.value == thread }?.key
        ?: throw CommandFailure("not_found", "会話が見つかりません")
    fun validate(raw: String): String {
        val name = raw.trim()
        if (name.length !in 1..32 || name.any { it.isISOControl() })
            throw CommandFailure("invalid_params", "会話名は1〜32文字で指定してください")
        if (name == MAIN || name in entries) throw CommandFailure("duplicate", "その会話名は使用中です")
        return name
    }
    fun add(name: String, thread: String) {
        require(thread.isNotBlank() && thread !in entries.values)
        entries[validate(name)] = thread
    }
    fun encode(): String = JSONArray().apply {
        for ((name, id) in entries) put(JSONObject().put("name", name).put("id", id))
    }.toString()
}
