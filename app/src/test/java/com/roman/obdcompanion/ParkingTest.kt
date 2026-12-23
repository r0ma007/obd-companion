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

    // ---- v1.7.0 engine-off trigger ----
    private fun runningDetector(): EngineOffDetector {
        val d = EngineOffDetector()
        assertEquals(EngineOffDetector.Event.NONE,
            d.onReading(900.0, 0.0, drove = true, nowMs = 0L))
        return d
    }

    @Test fun engineOffCandidateAfterTwoZeroRpm() {
        val d = runningDetector()
        assertEquals(EngineOffDetector.Event.NONE,
            d.onReading(0.0, 0.0, drove = true, nowMs = 10_000L))
        assertEquals(EngineOffDetector.Event.CANDIDATE,
            d.onReading(0.0, 0.0, drove = true, nowMs = 11_000L))
        assertEquals(10_000L, d.candidateSinceMs) // parking starts at switch-off
    }

    @Test fun engineOffCandidateOnEcuSilence() {
        val d = runningDetector()
        assertEquals(EngineOffDetector.Event.NONE,
            d.onReading(null, null, drove = true, nowMs = 10_000L))
        assertEquals(EngineOffDetector.Event.NONE,
            d.onReading(null, null, drove = true, nowMs = 12_000L))
        assertEquals(EngineOffDetector.Event.CANDIDATE,
            d.onReading(null, null, drove = true, nowMs = 14_000L))
    }

    @Test fun startStopRestartCancelsCandidate() {
        val d = runningDetector()
        d.onReading(0.0, 0.0, drove = true, nowMs = 10_000L)
        d.onReading(0.0, 0.0, drove = true, nowMs = 11_000L)
        // Light turns green, engine restarts: no parking saved.
        assertEquals(EngineOffDetector.Event.CANCELLED,
            d.onReading(850.0, 0.0, drove = true, nowMs = 25_000L))
        assertFalse(d.hasCandidate)
    }

    @Test fun drivingCancelsCandidate() {
        val d = runningDetector()
        d.onReading(0.0, 0.0, drove = true, nowMs = 10_000L)
        d.onReading(0.0, 0.0, drove = true, nowMs = 11_000L)
        assertEquals(EngineOffDetector.Event.CANCELLED,
            d.onReading(0.0, 20.0, drove = true, nowMs = 20_000L))
    }

    @Test fun candidateConfirmsOnlyAfterDelay() {
        val d = runningDetector()
        d.onReading(0.0, 0.0, drove = true, nowMs = 10_000L)
        d.onReading(0.0, 0.0, drove = true, nowMs = 11_000L)
        assertEquals(EngineOffDetector.Event.NONE,
            d.onReading(0.0, 0.0, drove = true, nowMs = 40_000L))
        assertEquals(EngineOffDetector.Event.CONFIRMED,
            d.onReading(0.0, 0.0, drove = true,
                nowMs = 10_000L + ParkingLogic.ENGINE_OFF_CONFIRM_MS))
        assertFalse(d.hasCandidate)
    }

    @Test fun noCandidateWithoutDriveOrRunning() {
        val parked = EngineOffDetector()
        parked.onReading(900.0, 0.0, drove = false, nowMs = 0L)
        assertEquals(EngineOffDetector.Event.NONE,
            parked.onReading(0.0, 0.0, drove = false, nowMs = 10_000L))
        assertEquals(EngineOffDetector.Event.NONE,
            parked.onReading(0.0, 0.0, drove = false, nowMs = 11_000L))
        // Rolling with engine off is not parking.
        val rolling = runningDetector()
        assertEquals(EngineOffDetector.Event.NONE,
            rolling.onReading(0.0, 30.0, drove = true, nowMs = 10_000L))
        assertEquals(EngineOffDetector.Event.NONE,
            rolling.onReading(0.0, 30.0, drove = true, nowMs = 11_000L))
    }

    // ---- v1.7.0 fix averaging / outliers ----
    private fun gps(lat: Double, lon: Double, acc: Float, at: Long) =
        Fix(lat, lon, acc, at, "gps")
    private fun net(lat: Double, lon: Double, acc: Float, at: Long) =
        Fix(lat, lon, acc, at, "network")

    @Test fun aggregateAveragesGpsAndIgnoresNetwork() {
        val fixes = listOf(
            gps(32.00000, 34.0, 8f, 1_000L),
            gps(32.00010, 34.0, 8f, 2_000L),
            gps(32.00005, 34.0, 8f, 3_000L),
            net(32.00500, 34.0, 40f, 2_500L)) // coarse network, ignored
        val agg = ParkingLogic.aggregateFixes(fixes)!!
        assertEquals(32.00005, agg.lat, 0.00003)
        assertTrue(agg.accuracyM < 8f)
        assertTrue(agg.isGps)
    }

    @Test fun aggregateTrimsOutlierAndFallsBackToNetwork() {
        val withOutlier = listOf(
            gps(32.0, 34.0, 6f, 1_000L), gps(32.00005, 34.0, 6f, 2_000L),
            gps(32.00002, 34.0, 6f, 3_000L), gps(32.01000, 34.0, 6f, 4_000L))
        assertEquals(32.0, ParkingLogic.aggregateFixes(withOutlier)!!.lat, 0.0001)
        val networkOnly = listOf(net(32.0, 34.0, 60f, 1_000L), net(32.0002, 34.0, 80f, 2_000L))
        val agg = ParkingLogic.aggregateFixes(networkOnly)!!
        assertFalse(agg.isGps)
        assertNull(ParkingLogic.aggregateFixes(emptyList()))
    }

    @Test fun consistentGoodFixesEarlyFinish() {
        val good = listOf(gps(32.0, 34.0, 8f, 0L), gps(32.00005, 34.0, 9f, 1_000L),
            gps(32.00002, 34.0, 10f, 2_000L))
        assertTrue(ParkingLogic.consistentGoodFixes(good))
        assertFalse(ParkingLogic.consistentGoodFixes(good.take(2)))
        val scattered = listOf(gps(32.0, 34.0, 8f, 0L), gps(32.001, 34.0, 8f, 1_000L),
            gps(32.00002, 34.0, 8f, 2_000L))
        assertFalse(ParkingLogic.consistentGoodFixes(scattered))
    }

    @Test fun captureOutlierRejected() {
        val collected = listOf(gps(32.0, 34.0, 8f, 0L), gps(32.00005, 34.0, 8f, 1_000L))
        assertTrue(ParkingLogic.isCaptureOutlier(collected, gps(32.005, 34.0, 8f, 2_000L)))
        assertFalse(ParkingLogic.isCaptureOutlier(collected, gps(32.00008, 34.0, 8f, 2_000L)))
        assertFalse(ParkingLogic.isCaptureOutlier(emptyList(), gps(32.005, 34.0, 8f, 2_000L)))
    }

    // ---- v1.7.0 "me" jump filter ----
    @Test fun meFilterRejectsNetworkJumpWhileGpsFresh() {
        val cur = gps(32.0, 34.0, 8f, 10_000L)
        val jump = net(32.003, 34.0, 50f, 11_000L)
        assertEquals(ParkingLogic.MeDecision.REJECT,
            ParkingLogic.acceptMeFix(cur, jump, null, nowMs = 11_000L))
    }

    @Test fun meFilterHoldsImplausibleJumpThenAcceptsCorrection() {
        val cur = gps(32.0, 34.0, 8f, 10_000L)
        val jump = gps(32.003, 34.0, 8f, 12_000L) // ~333 m in 2 s
        assertEquals(ParkingLogic.MeDecision.HOLD_OUTLIER,
            ParkingLogic.acceptMeFix(cur, jump, null, nowMs = 12_000L))
        val confirm = gps(32.00305, 34.0, 8f, 14_000L)
        assertEquals(ParkingLogic.MeDecision.ACCEPT,
            ParkingLogic.acceptMeFix(cur, confirm, jump, nowMs = 14_000L))
        // Normal walking step accepted; stale fix rejected.
        assertEquals(ParkingLogic.MeDecision.ACCEPT,
            ParkingLogic.acceptMeFix(cur, gps(32.00003, 34.0, 8f, 12_000L), null, 12_000L))
        assertEquals(ParkingLogic.MeDecision.REJECT,
            ParkingLogic.acceptMeFix(cur, gps(32.00003, 34.0, 8f, 12_000L), null, 60_000L))
    }

    // ---- v1.7.0 navigation view ----
    @Test fun navZoomKeepsCarVisibleUntilClamp() {
        val h = 800
        val near = ParkingLogic.navZoom(50.0, h, 32.0)
        val far = ParkingLogic.navZoom(500.0, h, 32.0)
        assertTrue(near > far)
        assertEquals(ParkingLogic.NAV_MIN_ZOOM,
            ParkingLogic.navZoom(20_000.0, h, 32.0), 0.001)
        assertTrue(ParkingLogic.navZoom(5.0, h, 32.0) <= ParkingLogic.NAV_MAX_ZOOM)
    }

    @Test fun edgeArrowAheadBehindAndOffScreen() {
        val w = 400; val h = 800; val zoom = 17.0
        // Car 100 m ahead: on screen, above the anchor, not behind.
        val ahead = ParkingLogic.edgeArrow(0.0, 100.0, w, h, 32.0, zoom, 44.0)
        assertFalse(ahead.offScreen); assertFalse(ahead.behind)
        assertEquals(w / 2.0, ahead.xPx, 1.0)
        assertTrue(ahead.yPx < h * ParkingLogic.NAV_ANCHOR_Y_FRAC)
        // Car far behind (facing 180 away): bottom edge, behind.
        val behind = ParkingLogic.edgeArrow(180.0, 2_000.0, w, h, 32.0, zoom, 44.0)
        assertTrue(behind.offScreen); assertTrue(behind.behind)
        assertEquals(h - 44.0, behind.yPx, 1.0)
        // Car far to the right: right edge, not behind.
        val right = ParkingLogic.edgeArrow(90.0, 2_000.0, w, h, 32.0, zoom, 44.0)
        assertTrue(right.offScreen); assertFalse(right.behind)
        assertEquals(w - 44.0, right.xPx, 1.0)
    }
}
