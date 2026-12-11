package org.fips.android

import java.util.UUID

/**
 * The GATT PSM fallback: when a FIPS advert carries no PSM service data, read
 * the listener PSM from a GATT characteristic instead.
 *
 * Apple's CoreBluetooth cannot put service data in an advert (a peripheral
 * advertises a local name and service UUIDs, nothing else), so an iPhone or
 * Mac listener shows up with the FIPS service UUID and no 0x9C90 PSM. It
 * serves the PSM over GATT instead (fips `transport/ble/psm.rs`):
 *
 * - service: the FIPS service UUID (the one the advert carries),
 * - characteristic: Apple's L2CAP PSM characteristic [CHARACTERISTIC_UUID],
 *   readable without encryption,
 * - value: the PSM as two bytes little-endian; trailing bytes are ignored.
 *
 * The read happens when the scan first sees such a peer. Its next sighting
 * then reports the read PSM through the usual scan path. The answer is kept
 * for [FRESH_MS] only: a restarted listener gets a new PSM, and a failed dial
 * at the kept PSM drops it at once.
 *
 * A peer that has no PSM characteristic (an older fips node advertising the
 * UUID alone) is remembered as [legacy] for [NO_PSM_BACKOFF_MS], and is
 * reported with PSM 0 as before, so nothing changes for it.
 *
 * This class is the policy (what to read, when, what to keep); [FipsBle]
 * owns the GATT calls. Pure and clock-injected so it is unit-tested on the
 * JVM; every method is synchronized.
 */
class GattPsm(private val now: () -> Long) {
    private class Kept(val psm: Int, val atMs: Long)

    private val kept = HashMap<String, Kept>()
    private val inFlight = HashSet<String>()
    private val retryAfter = HashMap<String, Long>()
    private val legacyUntil = HashMap<String, Long>()

    /** The PSM read for [addr] within [FRESH_MS], else 0. */
    @Synchronized
    fun keptPsm(addr: String): Int {
        val k = kept[addr] ?: return 0
        if (now() - k.atMs >= FRESH_MS) {
            kept.remove(addr)
            return 0
        }
        return k.psm
    }

    /** [addr] was asked recently and has no PSM characteristic: an older
     *  node, to be reported with PSM 0 as before. */
    @Synchronized
    fun legacy(addr: String): Boolean {
        val until = legacyUntil[addr] ?: return false
        if (now() >= until) {
            legacyUntil.remove(addr)
            return false
        }
        return true
    }

    /**
     * Claim a GATT read of [addr] if one is due: nothing fresh kept, no read
     * of it in flight, not inside a failure backoff, and fewer than
     * [MAX_IN_FLIGHT] reads running (each holds an LE connection slot).
     * A true return must be answered by [succeeded] or [failed].
     */
    @Synchronized
    fun claim(addr: String): Boolean {
        val t = now()
        if (keptPsm(addr) > 0) return false
        if (addr in inFlight || inFlight.size >= MAX_IN_FLIGHT) return false
        retryAfter[addr]?.let { if (t < it) return false else retryAfter.remove(addr) }
        prune(t)
        inFlight.add(addr)
        return true
    }

    /** A read of [addr] returned [psm] (already parsed). */
    @Synchronized
    fun succeeded(addr: String, psm: Int) {
        inFlight.remove(addr)
        if (psm <= 0) {
            markLegacy(addr)
            return
        }
        legacyUntil.remove(addr)
        kept[addr] = Kept(psm, now())
    }

    /**
     * A read of [addr] gave no PSM. [served] says whether the peer had the
     * PSM characteristic at all: one that has it but failed (busy, GATT 133)
     * is retried soon; one without it is an older node, asked again much
     * later and reported with PSM 0 meanwhile.
     */
    @Synchronized
    fun failed(addr: String, served: Boolean) {
        inFlight.remove(addr)
        if (served) retryAfter[addr] = now() + RETRY_BACKOFF_MS else markLegacy(addr)
    }

    /** A dial of [addr] at [psm] failed: forget a kept PSM that matches it,
     *  so the next sighting reads again instead of re-reporting a dead port. */
    @Synchronized
    fun dialFailed(addr: String, psm: Int) {
        if (kept[addr]?.psm == psm) kept.remove(addr)
    }

    @Synchronized
    fun clear() {
        kept.clear()
        inFlight.clear()
        retryAfter.clear()
        legacyUntil.clear()
    }

    private fun markLegacy(addr: String) {
        val until = now() + NO_PSM_BACKOFF_MS
        retryAfter[addr] = until
        legacyUntil[addr] = until
    }

    /** Bound the maps: a busy place shows many rotating addresses. */
    private fun prune(t: Long) {
        for (m in listOf(retryAfter, legacyUntil)) {
            if (m.size >= MAX_ENTRIES) m.entries.removeIf { t >= it.value }
            if (m.size >= MAX_ENTRIES) m.entries.minByOrNull { it.value }?.let { m.remove(it.key) }
        }
        if (kept.size >= MAX_ENTRIES) kept.entries.removeIf { t - it.value.atMs >= FRESH_MS }
        if (kept.size >= MAX_ENTRIES) kept.entries.minByOrNull { it.value.atMs }?.let { kept.remove(it.key) }
    }

    companion object {
        /** Apple's L2CAP PSM characteristic (CBUUIDL2CAPPSMCharacteristicString). */
        val CHARACTERISTIC_UUID: UUID = UUID.fromString("ABDD3056-28FA-441D-A470-55A75A52553A")

        /** How long a read PSM is reported without asking again. Short: the
         *  scan keeps seeing the peer, and a restarted listener moves port. */
        const val FRESH_MS = 60_000L

        /** After a failed read of a peer that has the characteristic. */
        const val RETRY_BACKOFF_MS = 15_000L

        /** After a peer with no PSM characteristic (or a zero PSM). */
        const val NO_PSM_BACKOFF_MS = 5 * 60_000L

        /** Concurrent reads; each holds an LE connection slot. */
        const val MAX_IN_FLIGHT = 2

        const val MAX_ENTRIES = 256

        /** Give up on a read that has not answered by now. */
        const val READ_TIMEOUT_MS = 8_000L

        /** The PSM in a characteristic value: two bytes little-endian,
         *  trailing bytes ignored; 0 when absent, short or zero. */
        fun parse(value: ByteArray?): Int {
            if (value == null || value.size < 2) return 0
            return (value[0].toInt() and 0xFF) or ((value[1].toInt() and 0xFF) shl 8)
        }
    }
}
