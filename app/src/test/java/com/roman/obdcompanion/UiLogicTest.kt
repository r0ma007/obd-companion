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
        val k = UiLogic.lastKnown(null, null, null, 0, 27.5, 59.0, 41156.0, 1000, false)
        assertEquals(27.5, k.liters!!, 0.001)
        assertEquals(41156.0, k.odometerKm!!, 0.001)
        assertTrue(k.stale)
        val live = UiLogic.lastKnown(20.0, 43.0, 41200.0, 2000, 27.5, 59.0, 41156.0, 1000, true)
        assertEquals(20.0, live.liters!!, 0.001); assertFalse(live.stale)
        val none = UiLogic.lastKnown(null, null, null, 0, -1.0, -1.0, -1.0, 0, false)
        assertNull(none.liters); assertFalse(none.stale)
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
        // Dead band: tiny compass jitter while standing does not move it.
        assertEquals(45.0, UiLogic.smoothHeadingTimed(45.0, 46.0, 50), 0.001)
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
        // Heading redraw throttle delta wraps across 0/360.
        assertEquals(20.0, UiLogic.headingDeltaDeg(350.0, 10.0), 0.001)
        assertEquals(0.0, UiLogic.headingDeltaDeg(45.0, 405.0), 0.001)
        assertEquals(180.0, UiLogic.headingDeltaDeg(0.0, 180.0), 0.001)
    }

    @Test fun displayPointSmoothing() {
        val lat = 32.08; val lon = 34.78
        val mLat = 1.0 / 111_320.0 // one metre north, in degrees
        // First fix seeds the display exactly.
        assertEquals(lat to lon, UiLogic.smoothDisplayPoint(null, null, lat, lon, 1000))
        // Sub-metre GPS noise does not move the display at all.
        assertEquals(lat to lon,
            UiLogic.smoothDisplayPoint(lat, lon, lat + 0.5 * mLat, lon, 1000))
        // A 2 m noise step moves it only part-way, never the full jump.
        val stepped = UiLogic.smoothDisplayPoint(lat, lon, lat + 2 * mLat, lon, 1000)
        val movedM = (stepped.first - lat) / mLat
        assertTrue(movedM in 0.5..1.5)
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
        assertTrue(lagM in 0.0..4.0)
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
