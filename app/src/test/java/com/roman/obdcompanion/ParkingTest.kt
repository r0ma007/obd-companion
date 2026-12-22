package com.roman.obdcompanion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parking logic (v1.4): distance, bearing, timer, cost, dedupe, fix choice. */
class ParkingTest {

    @Test fun haversineKnownDistance() {
        // 0.01 degree of latitude is about 1112 m.
        assertEquals(1112.0, ParkingLogic.haversineM(32.0, 34.0, 32.01, 34.0), 5.0)
        assertEquals(0.0, ParkingLogic.haversineM(32.0, 34.0, 32.0, 34.0), 0.001)
    }

    @Test fun bearingCardinalDirections() {
        assertEquals(0.0, ParkingLogic.bearingDeg(32.0, 34.0, 32.01, 34.0), 0.5)   // north
        assertEquals(90.0, ParkingLogic.bearingDeg(32.0, 34.0, 32.0, 34.01), 0.5)  // east
        assertEquals(180.0, ParkingLogic.bearingDeg(32.0, 34.0, 31.99, 34.0), 0.5) // south
        assertEquals(270.0, ParkingLogic.bearingDeg(32.0, 34.0, 32.0, 33.99), 0.5) // west
    }

    @Test fun arrowRotationRelativeToHeading() {
        assertEquals(0f, ParkingLogic.arrowRotationDeg(90.0, 90.0), 0.01f)
        assertEquals(90f, ParkingLogic.arrowRotationDeg(90.0, 0.0), 0.01f)
        assertEquals(270f, ParkingLogic.arrowRotationDeg(0.0, 90.0), 0.01f)
    }

    @Test fun elapsedFormat() {
        assertEquals("0:00", ParkingLogic.formatElapsed(0))
        assertEquals("1:05", ParkingLogic.formatElapsed(65_000))
        assertEquals("1:01:01", ParkingLogic.formatElapsed(3_661_000))
        assertEquals("25:00:00", ParkingLogic.formatElapsed(25 * 3_600_000L))
    }

    @Test fun costEstimateNeedsTariff() {
        assertNull(ParkingLogic.costEstimate(3_600_000, null))
        assertNull(ParkingLogic.costEstimate(3_600_000, 0.0))
        assertEquals(12.0, ParkingLogic.costEstimate(3_600_000, 12.0)!!, 0.001)
        assertEquals(6.0, ParkingLogic.costEstimate(1_800_000, 12.0)!!, 0.001)
    }

    @Test fun betterFixKeepsGoodEarlyFix() {
        val early = Fix(32.0, 34.0, 10f, 0L)
        // Later, more accurate but 500 m away: user walked off, keep early.
        val laterFar = Fix(32.0045, 34.0, 5f, 60_000L)
        assertEquals(early, ParkingLogic.betterFix(early, laterFar))
        // Nearby and better: take it.
        val laterNear = Fix(32.0001, 34.0, 5f, 10_000L)
        assertEquals(laterNear, ParkingLogic.betterFix(early, laterNear))
        // Poor current accuracy: better candidate wins anywhere.
        val poor = Fix(32.0, 34.0, 200f, 0L)
        assertEquals(laterFar, ParkingLogic.betterFix(poor, laterFar))
        assertEquals(poor, ParkingLogic.betterFix(poor, Fix(32.0, 34.0, 300f, 1L)))
        assertEquals(early, ParkingLogic.betterFix(null, early))
    }

    @Test fun duplicateDetection() {
        val active = ParkingRecord(id = 1, startedAtMs = 1_000_000L,
            lat = 32.0, lon = 34.0)
        // Same place, 5 minutes later (disconnect + manual stop).
        assertTrue(ParkingLogic.isDuplicate(active, 32.0002, 34.0, 1_300_000L))
        // Far away: a new parking.
        assertFalse(ParkingLogic.isDuplicate(active, 32.01, 34.0, 1_300_000L))
        // Same place but an hour later: new parking.
        assertFalse(ParkingLogic.isDuplicate(active, 32.0, 34.0, 1_000_000L + 3_600_000L))
        // No location on the new event, close in time: duplicate.
        assertTrue(ParkingLogic.isDuplicate(active, null, null, 1_100_000L))
        // Ended record never dedupes.
        val ended = active.copy(endedAtMs = 1_200_000L)
        assertFalse(ParkingLogic.isDuplicate(ended, 32.0, 34.0, 1_300_000L))
        assertFalse(ParkingLogic.isDuplicate(null, 32.0, 34.0, 1_300_000L))
    }

    @Test fun compassText() {
        assertEquals("צפון", ParkingLogic.compassText(0.0))
        assertEquals("מזרח", ParkingLogic.compassText(90.0))
        assertEquals("דרום־מערב", ParkingLogic.compassText(225.0))
    }

    @Test fun sinceParkedFormat() {
        // v1.6.5: time since last parking instead of a paid-state label.
        assertEquals("חנית עכשיו", ParkingLogic.formatSinceParked(0))
        assertEquals("חנית עכשיו", ParkingLogic.formatSinceParked(59_000))
        assertEquals("חנית לפני דקה", ParkingLogic.formatSinceParked(60_000))
        assertEquals("חנית לפני 5 דקות", ParkingLogic.formatSinceParked(5 * 60_000L))
        assertEquals("חנית לפני 59 דקות", ParkingLogic.formatSinceParked(59 * 60_000L))
        assertEquals("חנית לפני 1:00 שעות", ParkingLogic.formatSinceParked(60 * 60_000L))
        assertEquals("חנית לפני 2:35 שעות", ParkingLogic.formatSinceParked(155 * 60_000L))
        assertEquals("חנית לפני 23:59 שעות", ParkingLogic.formatSinceParked(1439 * 60_000L))
        assertEquals("חנית לפני יום", ParkingLogic.formatSinceParked(24 * 3_600_000L))
        assertEquals("חנית לפני 3 ימים", ParkingLogic.formatSinceParked(3 * 24 * 3_600_000L))
        assertEquals("חנית עכשיו", ParkingLogic.formatSinceParked(-5_000))
    }

    @Test fun deferShutdownOnlyWhileSearching() {
        // v1.6.5: FGS stays alive only for a running capture search,
        // with a hard cap of search window + margin.
        assertTrue(ParkingLogic.deferShutdownForCapture(captureSearching = true))
        assertFalse(ParkingLogic.deferShutdownForCapture(captureSearching = false))
        assertEquals(ParkingLogic.SEARCH_WINDOW_MS + 15_000L,
            ParkingLogic.CAPTURE_DEFER_TIMEOUT_MS)
    }

    @Test fun captureDecisionAfterDrive() {
        // Home case (v1.6.3): drove, car slept, speed stale -> capture.
        assertEquals(ParkingLogic.CaptureDecision.CAPTURE,
            ParkingLogic.captureDecision(true, freshSpeed = false, speedKmh = 0.0))
        // Stale speed above standstill defers to auto-stop capture.
        assertEquals(ParkingLogic.CaptureDecision.PENDING,
            ParkingLogic.captureDecision(true, freshSpeed = false, speedKmh = 40.0))
        assertEquals(ParkingLogic.CaptureDecision.CAPTURE,
            ParkingLogic.captureDecision(true, freshSpeed = true, speedKmh = 0.0))
        // Mid-drive BT drop: fresh speed -> pending, not a false parking.
        assertEquals(ParkingLogic.CaptureDecision.PENDING,
            ParkingLogic.captureDecision(true, freshSpeed = true, speedKmh = 50.0))
        // No drive this connection -> nothing.
        assertEquals(ParkingLogic.CaptureDecision.NONE,
            ParkingLogic.captureDecision(false, freshSpeed = false, speedKmh = 0.0))
    }
}
