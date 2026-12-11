package org.fips.android

/**
 * Bounds the Bluetooth dials fips asks for, per peer address.
 *
 * fips asks for a dial at every advert it is shown and retries on its own
 * timer. Without a bound, two things go wrong on a phone:
 *
 * - A `connect()` that hangs keeps its LE connection slot, and the next dial
 *   to the same peer queues up behind it. So at most one dial per address is
 *   in flight ([tryStart]), and [FipsBle] closes a dial still running after
 *   [WATCHDOG_MS].
 * - A peer whose listener moved, or a controller out of slots, fails every
 *   dial at once ("No resources Available"), and fips dials again right
 *   away: dozens of dials in seconds, which keeps the slots busy and the
 *   link down. So after a failed dial the same address waits, 1 s after the
 *   first failure and twice as long after each further one, up to
 *   [MAX_BACKOFF_MS]. A dial that connects clears it.
 *
 * A refused dial is answered at once as failed, so fips keeps no slot for it.
 * Pure and clock-injected so it is unit-tested on the JVM.
 */
class DialGate(private val now: () -> Long) {
    private class Backoff(val failures: Int, val until: Long)

    private val inFlight = HashSet<String>()
    private val backoff = HashMap<String, Backoff>()

    /** May a dial of [addr] start now? A true return must be answered by
     *  [finished]. */
    @Synchronized
    fun tryStart(addr: String): Boolean {
        if (addr in inFlight) return false
        val t = now()
        backoff[addr]?.let { if (t < it.until) return false }
        if (backoff.size >= MAX_ENTRIES) backoff.entries.removeIf { t >= it.value.until }
        inFlight.add(addr)
        return true
    }

    /** The dial of [addr] ended; [ok] when the channel connected. */
    @Synchronized
    fun finished(addr: String, ok: Boolean) {
        inFlight.remove(addr)
        if (ok) {
            backoff.remove(addr)
            return
        }
        val failures = (backoff[addr]?.failures ?: 0) + 1
        backoff[addr] = Backoff(failures, now() + backoffMs(failures))
    }

    @Synchronized
    fun clear() {
        inFlight.clear()
        backoff.clear()
    }

    companion object {
        /** A dial still running after this is closed (its slot freed). */
        const val WATCHDOG_MS = 15_000L

        const val FIRST_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 30_000L
        const val MAX_ENTRIES = 256

        /** The wait after the [failures]th failed dial in a row. */
        fun backoffMs(failures: Int): Long =
            if (failures <= 0) 0 else minOf(MAX_BACKOFF_MS, FIRST_BACKOFF_MS shl minOf(failures - 1, 15))
    }
}
