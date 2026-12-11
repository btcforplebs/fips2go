package org.fips.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class GattPsmTest {
    private var t = 1_000L
    private val g = GattPsm { t }

    @Test fun parseIsTwoBytesLittleEndianIgnoringTrailing() {
        assertEquals(0x0081, GattPsm.parse(byteArrayOf(0x81.toByte(), 0x00)))
        assertEquals(0xC0DE, GattPsm.parse(byteArrayOf(0xDE.toByte(), 0xC0.toByte(), 0x7F)))
        assertEquals(0, GattPsm.parse(byteArrayOf(0x25)))
        assertEquals(0, GattPsm.parse(null))
    }

    @Test fun characteristicIsApplesL2capPsm() {
        assertEquals(UUID.fromString("abdd3056-28fa-441d-a470-55a75a52553a"), GattPsm.CHARACTERISTIC_UUID)
    }

    @Test fun readOnceThenKeepUntilStale() {
        assertTrue(g.claim("A"))
        assertFalse("one read per peer at a time", g.claim("A"))
        g.succeeded("A", 0x0081)
        assertEquals(0x0081, g.keptPsm("A"))
        assertFalse("a fresh PSM is not read again", g.claim("A"))
        t += GattPsm.FRESH_MS
        assertEquals(0, g.keptPsm("A"))
        assertTrue("a stale PSM is read again", g.claim("A"))
    }

    @Test fun inFlightIsCapped() {
        repeat(GattPsm.MAX_IN_FLIGHT) { assertTrue(g.claim("P$it")) }
        assertFalse(g.claim("extra"))
        g.failed("P0", served = true)
        assertTrue(g.claim("extra"))
    }

    @Test fun busyPeerRetriesSoonOlderNodeIsLegacyForLong() {
        assertTrue(g.claim("busy")); g.failed("busy", served = true)
        assertTrue(g.claim("old")); g.failed("old", served = false)
        assertFalse("a busy peer is still not legacy", g.legacy("busy"))
        assertTrue("an older node is reported with PSM 0, as before", g.legacy("old"))
        assertFalse(g.claim("busy"))
        t += GattPsm.RETRY_BACKOFF_MS
        assertTrue(g.claim("busy"))
        assertFalse("an older node is not asked again soon", g.claim("old"))
        t += GattPsm.NO_PSM_BACKOFF_MS
        assertFalse(g.legacy("old"))
        assertTrue(g.claim("old"))
    }

    @Test fun zeroPsmMeansLegacyNotKept() {
        assertTrue(g.claim("Z")); g.succeeded("Z", 0)
        assertEquals(0, g.keptPsm("Z"))
        assertTrue(g.legacy("Z"))
    }

    @Test fun failedDialDropsMatchingKeptPsmOnly() {
        assertTrue(g.claim("A")); g.succeeded("A", 0x0081)
        g.dialFailed("A", 0x0083)
        assertEquals(0x0081, g.keptPsm("A"))
        g.dialFailed("A", 0x0081)
        assertEquals(0, g.keptPsm("A"))
        assertTrue("read again straight away after a dead port", g.claim("A"))
    }

    @Test fun mapsStayBoundedUnderRotatingAddresses() {
        val n = GattPsm.MAX_ENTRIES * 3
        repeat(n) { assertTrue(g.claim("R$it")); g.succeeded("R$it", 0x80 + (it % 64)) }
        var kept = 0
        repeat(n) { if (g.keptPsm("R$it") > 0) kept++ }
        assertTrue("kept $kept", kept <= GattPsm.MAX_ENTRIES)
        assertTrue("the newest survives", g.keptPsm("R${n - 1}") > 0)
    }
}
