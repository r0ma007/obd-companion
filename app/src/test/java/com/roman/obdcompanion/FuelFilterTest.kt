package com.roman.obdcompanion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** Fuel smoothing (v1.3.2): median + state-dependent EMA + parked snap. */
class FuelFilterTest {

    @Test fun firstReadingPassesThrough() {
        val f = FuelSmoother()
        assertEquals(27.5, f.onReading(27.5, 0.0), 0.001)
    }

    @Test fun drivingNoiseBarelyMovesDisplay() {
        val f = FuelSmoother()
        f.onReading(28.0, 60.0)
        // Cluster slosh while driving: ±2 L around the true level.
        var shown = 28.0
        for (raw in listOf(30.0, 26.0, 29.5, 26.5, 30.0, 26.0, 29.0, 27.0)) {
            shown = f.onReading(raw, 60.0)
            assertTrue("shown=$shown raw=$raw", abs(shown - 28.0) < 0.6)
        }
    }

    @Test fun singleSpikeRejectedByMedian() {
        val f = FuelSmoother()
        repeat(3) { f.onReading(28.0, 50.0) }
        val afterSpike = f.onReading(35.0, 50.0) // one wild reading
        assertTrue(abs(afterSpike - 28.0) < 0.3)
        val after = f.onReading(28.0, 50.0)
        assertTrue(abs(after - 28.0) < 0.3)
    }

    @Test fun parkedConvergesQuickly() {
        val f = FuelSmoother()
        f.onReading(28.0, 60.0)
        repeat(6) { f.onReading(26.0, 60.0) } // driving, slow drift down
        val driving = f.value!!
        assertTrue(driving > 27.0) // EMA alpha 0.1: still lagging
        var shown = driving
        repeat(4) { shown = f.onReading(26.0, 0.0) } // parked: alpha 0.5
        assertTrue("shown=$shown", abs(shown - 26.0) < 0.4)
    }

    @Test fun parkedRefuelSnapsInsteadOfSmearing() {
        val f = FuelSmoother()
        repeat(3) { f.onReading(12.0, 0.0) }
        // Refuel while parked: raw jumps and stays. Median needs
        // agreement, then the snap accepts the new level at once.
        f.onReading(45.0, 0.0)
        val shown = f.onReading(45.0, 0.0)
        assertEquals(45.0, shown, 0.001)
    }

    @Test fun drivingJumpDoesNotSnap() {
        val f = FuelSmoother()
        repeat(3) { f.onReading(12.0, 70.0) }
        f.onReading(45.0, 70.0)
        val shown = f.onReading(45.0, 70.0) // slope/slosh, not a refuel
        assertTrue("shown=$shown", shown < 20.0)
    }

    @Test fun resetForgetsLevel() {
        val f = FuelSmoother()
        f.onReading(28.0, 0.0)
        f.reset()
        assertEquals(40.0, f.onReading(40.0, 0.0), 0.001)
    }

    @Test fun logSanitizeStripsMacAndUrl() {
        val line = AppLog.sanitize(
            "adapter AA:BB:CC:DD:EE:FF url https://hooks.nabu.casa/secret123 done"
        )
        assertTrue(!line.contains("AA:BB"))
        assertTrue(!line.contains("nabu"))
        assertTrue(line.contains("[mac]") && line.contains("[url]"))
    }
}
