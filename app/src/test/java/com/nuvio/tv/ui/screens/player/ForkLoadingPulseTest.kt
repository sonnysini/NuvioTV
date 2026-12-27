package com.nuvio.tv.ui.screens.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ForkLoadingPulseTest {

    @Test
    fun breathesBetweenOneAndOnePointZeroFour() {
        // 4 s cycle: at rest, half way up at 1 s, top at 2 s, half way down at 3 s, rest at 4 s.
        assertEquals(1f, forkLoadingPulseScale(0L), 1e-6f)
        assertEquals(1.02f, forkLoadingPulseScale(1_000L), 1e-5f)
        assertEquals(1.04f, forkLoadingPulseScale(2_000L), 1e-5f)
        assertEquals(1.02f, forkLoadingPulseScale(3_000L), 1e-5f)
        assertEquals(1f, forkLoadingPulseScale(4_000L), 1e-5f)
    }

    @Test
    fun slowsDownAtBothEnds() {
        // A sine: near the top and near rest it barely moves (a linear pulse would be at 1.038 / 1.002).
        assertTrue(forkLoadingPulseScale(1_900L) > 1.0395f)
        assertTrue(forkLoadingPulseScale(2_100L) > 1.0395f)
        assertTrue(forkLoadingPulseScale(100L) < 1.0005f)
        assertTrue(forkLoadingPulseScale(3_900L) < 1.0005f)
    }

    @Test
    fun startsFromRestAndRepeats() {
        assertEquals(1f, forkLoadingPulseScale(-500L), 1e-6f)
        val t = 123_456L
        assertEquals(forkLoadingPulseScale(t), forkLoadingPulseScale(t + 4_000L * 25), 1e-6f)
    }

    @Test
    fun staysInRange() {
        for (t in -10_000L..10_000L step 37L) {
            val s = forkLoadingPulseScale(t)
            assertTrue("scale $s at $t", s >= 1f && s <= 1.0400001f)
        }
    }
}
