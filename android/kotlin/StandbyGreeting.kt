package jp.kohaku.roomlink

import java.time.Instant
import java.time.ZonedDateTime

/** Called only for sustained nearby motion. A distant movement must not erase an absence. */
internal class StandbyGreeting(private var lastGreetingMs: Long) {
    data class Greeting(val text: String, val gesture: String)

    private var watchingSince = 0L
    private var lastNearby: Long? = null
    private var returnCount = 0

    fun reset(now: Long) {
        watchingSince = now
        lastNearby = null
    }

    fun onNearby(now: Long, available: Boolean, local: ZonedDateTime): Greeting? {
        val previous = lastNearby
        lastNearby = now
        // Consume the whole approach, including when busy or during quiet hours.
        if (previous != null && now - previous < 15_000L) return null
        if (!available || local.hour !in 7..22) return null
        val wall = local.toInstant().toEpochMilli()
        val elapsed = wall - lastGreetingMs
        if (elapsed in 0L until 60 * 60_000L) return null
        val lastDate = Instant.ofEpochMilli(lastGreetingMs).atZone(local.zone).toLocalDate()
        val morning = local.hour < 11 && lastDate != local.toLocalDate()
        if (!morning && now - (previous ?: watchingSince) < 15 * 60_000L) return null

        lastGreetingMs = wall
        return if (morning) morningLine(local) else returnLine(local, returnCount++)
    }

    // Preview shares the real phrases but never consumes a greeting.
    fun preview(local: ZonedDateTime): Greeting =
        if (local.hour < 11) morningLine(local) else returnLine(local, returnCount)

    private fun morningLine(local: ZonedDateTime): Greeting {
        val weekday = "月火水木金土日"[local.dayOfWeek.value - 1]
        val time = if (local.minute == 0) "${local.hour}時" else "${local.hour}時${local.minute}分"
        return when (local.dayOfYear % 3) {
            0 -> Greeting("おはよう、今は${time}だよ。", "bounce")
            1 -> Greeting("おはよう。今日は${weekday}曜日だよ。", "nod")
            else -> Greeting("おはよう。今日も一緒に過ごせるね。", "wink")
        }
    }

    private fun returnLine(local: ZonedDateTime, count: Int): Greeting {
        val alternate = (local.dayOfYear + count) % 2 == 0
        return when {
            local.hour >= 21 && alternate -> Greeting("おかえり。あとはのんびりしようね。", "sway")
            local.hour >= 17 && !alternate -> Greeting("おかえり。今日も一日、おつかれさま。", "bow")
            alternate -> Greeting("おかえり。会えてうれしいな。", "bounce")
            else -> Greeting("おかえり。ちょっとひと息つこうよ。", "tilt")
        }
    }
}
