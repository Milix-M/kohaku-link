package jp.kohaku.roomlink

import jp.nuits.muse.protocol.VoiceCallEvent

/**
 * Only the head owns SpeechEngine. A stable opening phrase may start before
 * transcript.done, but the rest always comes from the final transcript.
 */
internal class CallPlayback(private val emit: (String, String) -> Unit) {
    private class Reply(val id: String) {
        var text = ""
        var cancelled = false
    }

    private val drafts = mutableMapOf<String, Reply>()
    private val queue = ArrayDeque<Reply>()
    private val retired = linkedSetOf<String>()
    @Volatile var busy = false
        private set

    /** Return one final transcript per turn for the SDK silence timer. */
    @Synchronized fun event(event: VoiceCallEvent): String? {
        when (event) {
            is VoiceCallEvent.ResponseStarted -> {
                val id = event.responseId.orEmpty()
                // Anonymous responses share a key. Explicit IDs are never reused.
                if (id.isEmpty()) retired.remove(id)
                if (id !in retired) drafts.getOrPut(id) { Reply(id) }
            }
            is VoiceCallEvent.TranscriptDelta -> delta(event.responseId.orEmpty(), event.text)
            is VoiceCallEvent.TranscriptDone -> return finish(event.responseId.orEmpty(), event.text)
            is VoiceCallEvent.ResponseDone -> {
                val id = event.responseId.orEmpty()
                if (event.status == null || event.status == "completed") return finish(id, "")
                cancel(id)
            }
            is VoiceCallEvent.PlaybackFlushed -> event.responseIds.forEach { cancel(it.orEmpty()) }
            else -> Unit
        }
        return null
    }

    private fun retire(id: String) {
        retired.add(id)
        if (retired.size > 100) retired.remove(retired.first())
    }

    private fun delta(id: String, words: String) {
        if (id in retired) return
        val item = drafts.getOrPut(id) { Reply(id) }
        if (item.text.length >= 4000) return
        item.text = (item.text + words).take(4000)
        if (busy && queue.first() !== item) return
        emit("caption", item.text)
        if (busy) return
        val first = KohakuPolicy.firstPhrase(item.text) ?: return
        queue.addLast(item)
        busy = true
        emit("sayFirst", first)
    }

    private fun finish(id: String, words: String): String? {
        if (id in retired) return null
        val item = drafts.remove(id) ?: Reply(id)
        val text = words.ifBlank { item.text }.trim().take(4000)
        if (text.isEmpty()) return null
        item.text = text
        retire(id)
        if (queue.firstOrNull() === item) {
            emit("sayDone", text)
        } else {
            queue.addLast(item)
            busy = true
            if (queue.size == 1) emit("say", text)
        }
        return text
    }

    private fun cancel(id: String) {
        retire(id)
        val draft = drafts.remove(id)
        val item = draft ?: queue.firstOrNull { it.id == id } ?: return
        if (queue.firstOrNull() !== item) {
            queue.remove(item)
        } else if (!item.cancelled) {
            // Wait for the main thread to stop this utterance before starting another.
            item.cancelled = true
            emit("sayCancel", "")
        }
    }

    @Synchronized fun complete(cancelled: Boolean) {
        val item = queue.firstOrNull() ?: return
        if (item.cancelled != cancelled || drafts[item.id] === item) return
        queue.removeFirst()
        busy = queue.isNotEmpty()
        if (busy) emit("say", queue.first().text)
    }

    @Synchronized fun clear() {
        drafts.keys.forEach(::retire)
        drafts.clear()
        queue.clear()
        busy = false
    }
}
