package jp.kohaku.roomlink

import android.os.SystemClock
import jp.nuits.muse.protocol.*
import kotlinx.coroutines.*
import org.json.JSONObject

/** Keep one unregistered transport. No call admission, microphone or media until checkout. */
internal class CallStandby(private val store: GadgetStateStore, private val scope: CoroutineScope) {
    private class Slot(val owner: String, val vm: String) {
        val done = CompletableDeferred<Unit>()
        var link: LinkSession? = null
        var opened = 0L
        var claimed = false
    }
    private var slot: Slot? = null
    private var worker: Job? = null
    @Volatile var lastWarm = false
        private set
    @Volatile var failures = 0
        private set

    @Synchronized fun stop() {
        slot?.done?.complete(Unit)
        slot = null
        worker?.cancel()
        worker = null
    }

    @Synchronized fun prepare(owner: String, vm: String) {
        if (slot?.owner == owner && slot?.vm == vm && worker?.isActive == true) return
        stop()
        val next = Slot(owner, vm)
        slot = next
        worker = scope.launch {
            var wait = 5000L
            while (isActive) {
                try {
                    if (store.loadPairing()?.pairingId != owner) return@launch
                    store.withCallSession(vm) { link ->
                        synchronized(this@CallStandby) {
                            if (slot !== next || !link.isReadyAndOpen) return@withCallSession
                            next.link = link
                            next.opened = SystemClock.elapsedRealtime()
                        }
                        wait = 5000L
                        while (!next.done.isCompleted) {
                            if (withTimeoutOrNull(5000) { next.done.await(); true } == true) break
                            val keep = synchronized(this@CallStandby) {
                                if (next.claimed) true
                                else if (slot !== next || !usable(next)) {
                                    next.link = null
                                    false
                                } else true
                            }
                            if (!keep) break
                        }
                    }
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                } catch (_: Exception) {
                    failures++
                }
                synchronized(this@CallStandby) {
                    next.link = null
                    if (slot !== next) return@launch
                }
                delay(wait)
                wait = (wait * 2).coerceAtMost(60_000L)
            }
        }
    }

    private fun usable(s: Slot) = SystemClock.elapsedRealtime() - s.opened < 25 * 60_000L &&
        s.link?.isReadyAndOpen == true

    @Synchronized fun status() = when {
        slot == null -> "idle"
        usable(checkNotNull(slot)) -> "ready"
        else -> "preparing"
    }

    suspend fun use(owner: String, vm: String, run: suspend (LinkSession) -> Unit) {
        val borrowed = synchronized(this) {
            val s = slot
            if (s != null && s.owner == owner && s.vm == vm && usable(s)) {
                s.claimed = true
                slot = null
                worker = null
                s to checkNotNull(s.link)
            } else {
                stop()
                null
            }
        }
        lastWarm = borrowed != null
        if (borrowed == null) {
            if (store.loadPairing()?.pairingId != owner) throw java.io.IOException("Pairing changed")
            store.withCallSession(vm) { run(it) }
        } else {
            // The producer owns the socket until the SDK has finished sending end-call.
            try { run(borrowed.second) } finally { borrowed.first.done.complete(Unit) }
        }
    }
}

/** The SDK supplies the original UTF-8 POST body. Only an explicit end acknowledgement clears it automatically. */
internal data class PendingEnd(val owner: String, val vm: String, val body: String, val created: Long,
                               val tries: Int = 0, val rejected: Boolean = false) {
    fun delayMs() = 1000L shl tries.coerceIn(0, 5)
    fun matches(pairing: String, target: String) = owner == pairing && vm == target
    fun exhausted(now: Long) = rejected || tries >= 7 || now - created !in 0L..600_000L
    fun encode() = JSONObject().put("owner", owner).put("vm", vm).put("body", body)
        .put("created", created).put("tries", tries).put("rejected", rejected).toString()
    companion object {
        fun decode(raw: String?): PendingEnd? {
            if (raw == null) return null
            val j = JSONObject(raw)
            return PendingEnd(j.getString("owner"), j.getString("vm"), j.getString("body"),
                j.getLong("created"), j.getInt("tries"), j.getBoolean("rejected"))
        }
    }
}
