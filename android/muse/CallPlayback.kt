package jp.kohaku.roomlink

/** Only the head owns SpeechEngine. Replacing a running utterance loses its completion callback. */
internal class CallPlayback(private val speak: (String) -> Unit) {
    private val queue = ArrayDeque<String>()
    @Volatile var busy = false
        private set

    @Synchronized fun enqueue(text: String) {
        queue.addLast(text)
        busy = true
        if (queue.size == 1) speak(text)
    }

    @Synchronized fun complete() {
        if (queue.isEmpty()) return
        queue.removeFirst()
        busy = queue.isNotEmpty()
        if (busy) speak(queue.first())
    }

    @Synchronized fun clear() {
        queue.clear()
        busy = false
    }
}
