package org.fips.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DialGateTest {
    private var t = 1_000L
    private val g = DialGate { t }

    @Test fun oneDialPerAddressAtATime() {
        assertTrue(g.tryStart("A"))
        assertFalse("a second dial of A waits for the first", g.tryStart("A"))
        assertTrue("another peer is not held up", g.tryStart("B"))
        g.finished("A", ok = true)
        assertTrue(g.tryStart("A"))
    }

    @Test fun failedDialsBackOffAndDoubleUpToTheCap() {
        assertTrue(g.tryStart("A")); g.finished("A", ok = false)
        assertFalse("no redial straight after a failure", g.tryStart("A"))
        t += 999; assertFalse(g.tryStart("A"))
        t += 1; assertTrue(g.tryStart("A")); g.finished("A", ok = false)
        t += 1_999; assertFalse("the second wait is twice as long", g.tryStart("A"))
        t += 1; assertTrue(g.tryStart("A"))
        assertEquals(DialGate.MAX_BACKOFF_MS, DialGate.backoffMs(20))
    }

    @Test fun aStormOfFailuresDialsOnlyAFewTimes() {
        // fips asking every 100 ms for 15 s at a peer that always fails.
        var dials = 0
        repeat(150) {
            if (g.tryStart("A")) { dials++; g.finished("A", ok = false) }
            t += 100
        }
        assertTrue("dialled $dials times in 15 s", dials <= 5)
    }

    @Test fun aConnectedDialClearsTheBackoff() {
        assertTrue(g.tryStart("A")); g.finished("A", ok = false)
        t += 1_000
        assertTrue(g.tryStart("A")); g.finished("A", ok = true)
        assertTrue(g.tryStart("A")); g.finished("A", ok = false)
        t += 1_000
        assertTrue("back to the first wait after a success", g.tryStart("A"))
    }

    @Test fun clearForgetsEverything() {
        assertTrue(g.tryStart("A")); g.finished("A", ok = false)
        assertTrue(g.tryStart("B"))
        g.clear()
        assertTrue(g.tryStart("A"))
        assertTrue(g.tryStart("B"))
    }
}
