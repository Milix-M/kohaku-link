package jp.kohaku.roomlink

/** Presentation only. Unstructured replies and the complete text in the detail view stay intact. */
internal object HomeText {
    data class Appointment(val time: String, val title: String)

    private val time = Regex("""(?:[-*•・][\s　]*)?((?:[01]?\d|2[0-3]))[:：]([0-5]\d)[\s　]+(.+)""")
    private val bullet = Regex("""^(?:[-*]\s+|[•・][\s　]*)""")

    fun agenda(text: String): List<Appointment>? {
        val rows = ArrayList<Appointment>()
        for (line in text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }) {
            val (h, m, title) = time.matchEntire(line)?.destructured ?: return null
            rows.add(Appointment("$h:$m", title))
        }
        return rows.ifEmpty { null }
    }

    fun items(text: String): List<String> =
        text.lines().map { it.trim().replaceFirst(bullet, "") }.filter { it.isNotBlank() }
}
