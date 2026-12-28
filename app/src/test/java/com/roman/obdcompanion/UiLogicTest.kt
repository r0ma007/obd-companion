package com.roman.obdcompanion

import org.junit.Assert.*
import org.junit.Test

class UiLogicTest {
    @Test fun consumptionFromRefuelSegmentOnly() {
        // No integration fallback (v1.6): hidden until a real segment.
        assertNull(UiLogic.consumptionL100(null, null))
        assertNull(UiLogic.consumptionL100(40.0, null))
        assertNull(UiLogic.consumptionL100(40.0, 30.0)) // segment too short
        assertEquals(8.0, UiLogic.consumptionL100(40.0, 500.0)!!, 0.001)
        assertNull(UiLogic.consumptionL100(40.0, 2000.0)) // 2.0 implausible
        assertNull(UiLogic.consumptionL100(40.0, 100.0)) // 40 implausible
    }

    @Test fun numUnitBidiIsolated() {
        val v = UiLogic.numUnit("21.6 ל׳")
        assertTrue(v.startsWith("\u2068")); assertTrue(v.endsWith("\u2069"))
        assertTrue(v.contains("21.6"))
    }

    @Test fun lastKnownDisconnected() {
        val k = UiLogic.lastKnown(null, null, 0, 27.5, 41156.0, 1000, false, 50.0)
        assertEquals(27.5, k.liters!!, 0.001)
        assertEquals(55.0, k.pct!!, 0.001)
        assertEquals(41156.0, k.odometerKm!!, 0.001)
        assertTrue(k.stale)
        val live = UiLogic.lastKnown(20.0, 41200.0, 2000, 27.5, 41156.0, 1000, true, 50.0)
        assertEquals(20.0, live.liters!!, 0.001)
        assertEquals(40.0, live.pct!!, 0.001); assertFalse(live.stale)
        val none = UiLogic.lastKnown(null, null, 0, -1.0, -1.0, 0, false, 50.0)
        assertNull(none.liters); assertNull(none.pct); assertFalse(none.stale)
    }


    @Test fun displayFuelSenderFullCalibration() {
        // Roman 2026-12-25: sender reads 47.2 on a truly full 50 L
        // tank; display must show the truth, 50 L / 100%, missing 0.
        val full = UiLogic.displayFuel(47.2, 50.0, 47.2)!!
        assertEquals(50.0, full.liters, 0.001)
        assertEquals(100.0, full.pct, 0.001)
        assertEquals(0.0, full.missingLiters, 0.001)
        // Smoothed just under the raw full step still snaps to full.
        assertEquals(100.0, UiLogic.displayFuel(47.0, 50.0, 47.2)!!.pct, 0.001)
        // Half sender = half tank, missing the other half.
        val half = UiLogic.displayFuel(23.6, 50.0, 47.2)!!
        assertEquals(25.0, half.liters, 0.001)
        assertEquals(50.0, half.pct, 0.001)
        assertEquals(25.0, half.missingLiters, 0.001)
        assertNull(UiLogic.displayFuel(null, 50.0, 47.2))
        // Disconnected last-known uses the same truth scale.
        val k = UiLogic.lastKnown(null, null, 0, 47.0, 41348.0, 1000, false, 50.0, 47.2)
        assertEquals(50.0, k.liters!!, 0.001)
        assertEquals(100.0, k.pct!!, 0.001)
        assertEquals(0.0, k.missingLiters!!, 0.001)
        // Sensor reading rides along for "מלא · חיישן 47.0 ל׳" (2026-12-27).
        assertEquals(47.0, k.sensorLiters!!, 0.001)
        val liveFull = UiLogic.lastKnown(47.2, 41348.0, 2000, -1.0, -1.0, 0,
            true, 50.0, 47.2)
        assertEquals(47.2, liveFull.sensorLiters!!, 0.001)
    }

    @Test fun updatedTextRelative() {
        val now = 1_700_000_000_000L
        assertEquals("עודכן עכשיו", UiLogic.updatedText(now - 10_000, now))
        assertEquals("עודכן לפני 12 דק׳", UiLogic.updatedText(now - 12 * 60_000, now))
        assertEquals("", UiLogic.updatedText(0, now))
    }

    @Test fun zoomAndBounds() {
        assertEquals(19.0, UiLogic.zoomForDistanceM(42.0), 0.001)
        assertTrue(UiLogic.zoomForDistanceM(200.0) > UiLogic.zoomForDistanceM(5000.0))
        assertTrue(UiLogic.boundsPaddingDeg(32.0, 34.0, 32.001, 34.001) > 0)
    }

    @Test fun headingSmoothingTimedWrapsAndSettles() {
        // 350 -> 10 crosses 0 the short way, never swings via 180.
        var h: Double? = 350.0
        repeat(60) { h = UiLogic.smoothHeadingTimed(h, 10.0, 50) }
        assertEquals(10.0, h!!, 2.0)
        // v1.7.1 fixed tau=700 ms (simple over precise): a 90-degree
        // turn is deliberately not settled after 1 s...
        h = 0.0
        repeat(20) { h = UiLogic.smoothHeadingTimed(h, 90.0, 50) }
        assertTrue(h!! in 60.0..75.0)
        // ...but settles within ~3 s at 20 samples/s...
        repeat(40) { h = UiLogic.smoothHeadingTimed(h, 90.0, 50) }
        assertEquals(90.0, h!!, 2.0)
        // ...and at the same wall-clock rate with fewer, larger steps.
        h = 0.0
        repeat(12) { h = UiLogic.smoothHeadingTimed(h, 90.0, 250) }
        assertEquals(90.0, h!!, 2.0)
        // v1.8.0: no dead band — tiny jitter moves it only a tiny
        // step, and the 10 Hz draw loop is the only gate.
        val jitter = UiLogic.smoothHeadingTimed(45.0, 46.0, 100)
        assertTrue(jitter in 45.0..45.2)
        // One 100 ms draw-loop step of a 90-degree turn is small.
        val step = UiLogic.smoothHeadingTimed(0.0, 90.0, 100)
        assertTrue(step in 5.0..20.0)
        // First sample and 0/360 normalization.
        assertEquals(10.0, UiLogic.smoothHeadingTimed(null, 370.0, 50), 0.001)
        assertEquals(0f, UiLogic.mapRotationDeg(90.0, 0f, false))
        assertEquals(-90f, UiLogic.mapRotationDeg(90.0, 0f, true))
    }

    @Test fun parkingCrashGuards() {
        // Entering parking with no/invalid fix must never reach GeoPoint.
        assertTrue(UiLogic.validLatLon(32.08, 34.78))
        assertFalse(UiLogic.validLatLon(Double.NaN, 34.78))
        assertFalse(UiLogic.validLatLon(32.08, Double.POSITIVE_INFINITY))
        assertFalse(UiLogic.validLatLon(91.0, 34.78))
        assertFalse(UiLogic.validLatLon(32.08, 181.0))
    }

    @Test fun continuousNavZoomAndZoomSmoothing() {
        val h = 1000
        // Same geometry as the bucketed ParkingLogic.navZoom, within
        // its half-step bucket, but not itself bucketed to 0.5.
        for (d in listOf(30.0, 80.0, 200.0, 700.0, 3000.0)) {
            val cont = UiLogic.navZoomContinuous(d, h, 32.0)
            assertEquals(ParkingLogic.navZoom(d, h, 32.0), cont, 0.26)
            assertTrue(cont in 14.0..19.0)
        }
        val z1 = UiLogic.navZoomContinuous(300.0, h, 32.0)
        val z2 = UiLogic.navZoomContinuous(330.0, h, 32.0)
        assertTrue(z1 > z2) // closer car, higher zoom, smoothly
        assertTrue(kotlin.math.abs(z1 - z2) < 0.5) // no half-step jump
        assertEquals(14.0, UiLogic.navZoomContinuous(20_000.0, h, 32.0), 0.001)
        assertEquals(17.0, UiLogic.navZoomContinuous(100.0, 0, 32.0), 0.001)
        // Displayed zoom chases in small 100 ms steps, then settles.
        assertEquals(18.0, UiLogic.smoothZoom(null, 18.0, 100), 0.001)
        var z: Double? = 15.0
        val first = UiLogic.smoothZoom(z, 18.0, 100)
        assertTrue(first in 15.0..15.6)
        repeat(30) { z = UiLogic.smoothZoom(z, 18.0, 100) }
        assertEquals(18.0, z!!, 0.05)
    }

    @Test fun displayPointSmoothing() {
        val lat = 32.08; val lon = 34.78
        val mLat = 1.0 / 111_320.0 // one metre north, in degrees
        // First fix seeds the display exactly.
        assertEquals(lat to lon, UiLogic.smoothDisplayPoint(null, null, lat, lon, 1000))
        // Sub-metre GPS noise does not move the display at all.
        assertEquals(lat to lon,
            UiLogic.smoothDisplayPoint(lat, lon, lat + 0.5 * mLat, lon, 1000))
        // A 2 m noise step moves it only part-way, never the full
        // jump; one 100 ms draw-loop step moves it only a little.
        val stepped = UiLogic.smoothDisplayPoint(lat, lon, lat + 2 * mLat, lon, 1000)
        val movedM = (stepped.first - lat) / mLat
        assertTrue(movedM in 0.5..1.8)
        val tick = UiLogic.smoothDisplayPoint(lat, lon, lat + 2 * mLat, lon, 100)
        assertTrue((tick.first - lat) / mLat in 0.0..0.5)
        // No elapsed time, no movement.
        assertEquals(lat to lon,
            UiLogic.smoothDisplayPoint(lat, lon, lat + 10 * mLat, lon, 0))
        // Steady walking (1.4 m/s, 1 fix/s) is followed with a lag
        // of only a few metres, not left behind.
        var dLat = lat; var dLon = lon; var tLat = lat
        repeat(20) {
            tLat += 1.4 * mLat
            val p = UiLogic.smoothDisplayPoint(dLat, dLon, tLat, lon, 1000)
            dLat = p.first; dLon = p.second
        }
        val lagM = (tLat - dLat) / mLat
        assertTrue(lagM in 0.0..2.0)
        // Standing still after walking, the display settles on target.
        repeat(10) {
            val p = UiLogic.smoothDisplayPoint(dLat, dLon, tLat, lon, 1000)
            dLat = p.first; dLon = p.second
        }
        assertEquals(tLat, dLat, 1.5 * mLat)
    }

    @Test fun bannerPriority() {
        assertEquals(UiLogic.Banner.CODES, UiLogic.banner(1, false, 5.0, true, true))
        assertEquals(UiLogic.Banner.LOW_FUEL, UiLogic.banner(0, false, 10.0, true, true))
        assertEquals(UiLogic.Banner.PAID_PARKING, UiLogic.banner(0, false, 50.0, true, true))
        assertEquals(UiLogic.Banner.NONE, UiLogic.banner(0, false, 50.0, false, false))
    }
}
