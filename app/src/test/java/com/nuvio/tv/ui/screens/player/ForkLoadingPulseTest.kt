package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ForkLoadingPulseTest {

    @Test
    fun pulsesLikeTheLoadingLogo() {
        // Upstream: 1 -> 1.04 in 2 s, linear, then back (RepeatMode.Reverse).
        assertEquals(1f, forkLoadingPulseScale(0L), 1e-6f)
        assertEquals(1.02f, forkLoadingPulseScale(1_000L), 1e-6f)
        assertEquals(1.04f, forkLoadingPulseScale(2_000L), 1e-6f)
        assertEquals(1.02f, forkLoadingPulseScale(3_000L), 1e-6f)
        assertEquals(1f, forkLoadingPulseScale(4_000L), 1e-6f)
    }

    @Test
    fun sameClockSameScale() {
        // Two logos reading the same frame time are in step, whenever each one started.
        val now = 123_456_789L
        assertEquals(forkLoadingPulseScale(now), forkLoadingPulseScale(now + 4_000L * 1_000), 1e-6f)
        assertEquals(forkLoadingPulseScale(now - 4_000L), forkLoadingPulseScale(now), 1e-6f)
    }

    @Test
    fun staysInRange() {
        for (t in -10_000L..10_000L step 37L) {
            val s = forkLoadingPulseScale(t)
            assertTrue("scale $s at $t", s >= 1f && s <= 1.0400001f)
        }
    }
}
