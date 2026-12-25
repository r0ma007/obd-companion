package com.roman.obdcompanion

import org.junit.Assert.*
import org.junit.Test

class RefuelTest {
    @Test fun stableLevelMedianAndSpread() {
        assertEquals(20.0, RefuelLogic.stableLevel(listOf(19.5, 20.0, 20.5))!!, 0.001)
        assertNull(RefuelLogic.stableLevel(listOf(18.0, 20.0, 22.0))) // driving noise
        assertNull(RefuelLogic.stableLevel(listOf(20.0, 20.0)))
    }

    @Test fun stepThreshold() {
        assertFalse(RefuelLogic.isStep(20.0, 22.0, 47.0))
        assertFalse(RefuelLogic.isStep(20.0, 29.0, 47.0)) // 9L < 20% of 47
        assertTrue(RefuelLogic.isStep(20.0, 29.5, 47.0)) // >=9.4L = 20%
        assertTrue(RefuelLogic.isStep(20.0, 35.0, 47.0))
        assertFalse(RefuelLogic.isStep(null, 35.0, 47.0))
        assertFalse(RefuelLogic.isStep(35.0, 20.0, 47.0)) // drop is not refuel
    }

    @Test fun riseOver20PercentWithin3Minutes() {
        val t0 = 1_000_000L
        fun series(vararg pts: Pair<Long, Double>) = pts.toList()
        // 15L stable, then 38L stable 2 minutes later: >20% of 47.
        val hit = RefuelLogic.detectRise(series(
            t0 to 15.0, t0 + 10_000 to 15.5, t0 + 20_000 to 14.5,
            t0 + 120_000 to 37.0, t0 + 130_000 to 38.0, t0 + 140_000 to 38.5), 47.0)
        assertNotNull(hit); assertEquals(15.0, hit!!.first, 0.001)
        // Same rise spread over 10 minutes: slow drift, not a refuel.
        val slow = RefuelLogic.detectRise(series(
            t0 to 15.0, t0 + 10_000 to 15.5, t0 + 20_000 to 14.5,
            t0 + 600_000 to 37.0, t0 + 610_000 to 38.0, t0 + 620_000 to 38.5), 47.0)
        assertNull(slow)
        // Noise around a level: no detection.
        val noise = RefuelLogic.detectRise(series(
            t0 to 20.0, t0 + 10_000 to 22.0, t0 + 20_000 to 18.0,
            t0 + 30_000 to 21.0, t0 + 40_000 to 19.0, t0 + 50_000 to 20.5), 47.0)
        assertNull(noise)
        // App off during refuel: early candidate ignores elapsed clock.
        assertNotNull(RefuelLogic.earlyCandidate(15.0, listOf(37.0, 38.0, 38.5), 47.0))
    }

    @Test fun refuelThenImmediateDrive() {
        // Few/no standstill samples: first moving readings vs baseline.
        assertEquals(38.0, RefuelLogic.earlyCandidate(15.0, listOf(37.0, 39.0, 38.0), 47.0)!!, 0.001)
        assertNull(RefuelLogic.earlyCandidate(15.0, listOf(37.0, 39.0), 47.0)) // too few
        assertNull(RefuelLogic.earlyCandidate(15.0, listOf(16.0, 14.0, 15.0), 47.0)) // no step
        assertNull(RefuelLogic.earlyCandidate(15.0, listOf(30.0, 40.0, 38.0), 47.0)) // wild spread
        assertNull(RefuelLogic.earlyCandidate(null, listOf(37.0, 39.0, 38.0), 47.0))
    }

    @Test fun odoEstimate() {
        assertEquals(41156.0, RefuelLogic.estimateOdo(41150.0, 41156.0, 0.0)!!, 0.001)
        assertEquals(41153.0, RefuelLogic.estimateOdo(41150.0, 41156.0, 3.0)!!, 0.001)
        assertEquals(41150.0, RefuelLogic.estimateOdo(41150.0, 41156.0, 20.0)!!, 0.001)
        assertEquals(41150.0, RefuelLogic.estimateOdo(41150.0, null, 0.0)!!, 0.001)
    }

    @Test fun segmentConsumption() {
        assertEquals(7.5, RefuelLogic.segmentConsumption(30.0, 400.0)!!, 0.001)
        assertNull(RefuelLogic.segmentConsumption(30.0, 10.0))
    }

    @Test fun calibrationMedianConfirmedOnly() {
        fun sample(pump: Double, before: Double, after: Double, confirmed: Boolean = true) =
            CalibSample(pump, before, after, confirmed)
        // Auto estimates never teach.
        assertNull(RefuelLogic.calibrationFactor(listOf(
            sample(30.0, 10.0, 40.0, confirmed = false))))
        assertNull(RefuelLogic.calibrationFactor(emptyList()))
        // Median of ratios, one outlier rejected by the median.
        val r = RefuelLogic.calibrationFactor(listOf(
            sample(33.0, 10.0, 40.0),   // 1.10
            sample(31.5, 5.0, 35.0),    // 1.05
            sample(60.0, 0.0, 40.0),    // 1.50 outlier (typo)
            sample(32.4, 8.0, 38.0)))!! // 1.08
        assertEquals(1.09, r.first, 0.001); assertEquals(4, r.second) // true median
        // Only the last 5 confirmed samples count.
        val many = (1..8).map { sample(30.0, 10.0, 40.0) } +
            listOf(sample(20.0, 10.0, 30.0))
        assertEquals(5, RefuelLogic.calibrationFactor(many)!!.second)
        // Factor is clamped.
        val clamped = RefuelLogic.calibrationFactor(listOf(
            sample(45.0, 0.0, 30.0), sample(45.0, 0.0, 30.0)))!!
        assertEquals(1.4, clamped.first, 0.001)
    }

    @Test fun calibrationPrefersBigRefuels() {
        // >=15 L samples win over small ones (gauge quantization).
        val r = RefuelLogic.calibrationFactor(listOf(
            CalibSample(10.0, 20.0, 28.0, true),   // 1.25 small
            CalibSample(33.0, 10.0, 40.0, true),   // 1.10 big
            CalibSample(31.5, 5.0, 35.0, true)))!! // 1.05 big
        assertEquals(2, r.second)
        assertEquals(1.075, r.first, 0.001) // true median of two
        // With only small samples, they still teach.
        val small = RefuelLogic.calibrationFactor(listOf(
            CalibSample(10.0, 20.0, 28.0, true)))!!
        assertEquals(1.25, small.first, 0.001); assertEquals(1, small.second)
        // No gauge levels stored -> cannot teach.
        assertNull(RefuelLogic.calibrationFactor(listOf(
            CalibSample(30.0, -1.0, -1.0, true))))
    }

    @Test fun priceDerivationTotalIsTruth() {
        assertEquals(210.0, RefuelLogic.totalFromPerLiter(7.0, 30.0), 0.001)
        assertEquals(7.0, RefuelLogic.perLiterFromTotal(210.0, 30.0), 0.001)
        assertEquals(0.0, RefuelLogic.totalFromPerLiter(0.0, 30.0), 0.001)
        assertEquals(0.0, RefuelLogic.perLiterFromTotal(210.0, 0.0), 0.001)
        // Correcting liters keeps total paid; per-liter re-derives.
        assertEquals(210.0 / 28.0, RefuelLogic.perLiterFromTotal(210.0, 28.0), 0.001)
    }

    @Test fun derivedCountersAndSegments() {
        assertEquals(120.0, RefuelLogic.kmSinceRefuel(41300.0, 41180.0, 999.0), 0.001)
        // Deleting the latest record falls back to the previous refuel.
        assertEquals(620.0, RefuelLogic.kmSinceRefuel(41300.0, 40680.0, 999.0), 0.001)
        assertEquals(45.0, RefuelLogic.kmSinceRefuel(null, 41180.0, 45.0), 0.001)
        assertEquals(45.0, RefuelLogic.kmSinceRefuel(41000.0, 41180.0, 45.0), 0.001)
        assertEquals(500.0, RefuelLogic.segmentKm(41680.0, 41180.0)!!, 0.001)
        assertNull(RefuelLogic.segmentKm(41180.0, 41680.0))
        assertNull(RefuelLogic.segmentKm(0.0, 41180.0))
    }

    @Test fun manualEntrySuppressesSameFillDetection() {
        val t0 = 1_000_000_000L
        assertTrue(RefuelLogic.isSameFillAsManual(t0, 32.0, t0 + 3600_000, 30.0))
        assertFalse(RefuelLogic.isSameFillAsManual(t0, 32.0, t0 + 13 * 3600_000, 30.0))
        assertFalse(RefuelLogic.isSameFillAsManual(t0, 32.0, t0 + 3600_000, 15.0))
        assertFalse(RefuelLogic.isSameFillAsManual(0, 32.0, t0, 30.0))
        // A second, later refuel is a different fill and records normally.
        assertFalse(RefuelLogic.isSameFillAsManual(t0, 32.0, t0 + 2 * 24 * 3600_000, 31.0))
    }

    @Test fun fullClassificationAndLearning() {
        // Sender-full 47.2, slack 1.0: 46.5 after = full, 44 = partial.
        assertTrue(RefuelLogic.isFullFill(47.2, 47.2))
        assertTrue(RefuelLogic.isFullFill(46.5, 47.2))
        assertFalse(RefuelLogic.isFullFill(44.0, 47.2))
        assertFalse(RefuelLogic.isFullFill(-1.0, 47.2))
        // Learning moves at most 0.3 per full fill, ignores outliers.
        assertEquals(47.5, RefuelLogic.learnFullReading(47.2, 47.9), 0.001)
        assertEquals(46.9, RefuelLogic.learnFullReading(47.2, 46.9), 0.001)
        assertEquals(47.2, RefuelLogic.learnFullReading(47.2, 44.0), 0.001)
        assertEquals(47.2, RefuelLogic.learnFullReading(47.2, 50.5), 0.001)
    }

    @Test fun fullToFullConsumptionWithPartialBetween() {
        fun rec(odo: Double, liters: Double, full: Boolean, confirmed: Boolean = true) =
            Refuel(0, 0, liters, 0.0, odo, 0.0, false, confirmed = confirmed, full = full)
        // Newest first: closing full 30 L at 41500, partial 10 L,
        // opening full at 41000. (30+10)/500*100 = 8.0.
        val refs = listOf(rec(41500.0, 30.0, true), rec(41300.0, 10.0, false),
            rec(41000.0, 43.73, true))
        assertEquals(8.0, RefuelLogic.fullToFullConsumption(refs)!!, 0.001)
        // Only one full fill yet: no true consumption.
        assertNull(RefuelLogic.fullToFullConsumption(refs.drop(1)))
        // Unconfirmed estimate in segment: not true yet.
        val unconf = listOf(rec(41500.0, 30.0, true, confirmed = false),
            rec(41000.0, 43.73, true))
        assertNull(RefuelLogic.fullToFullConsumption(unconf))
        // A later partial keeps the last full-to-full value.
        val later = listOf(rec(41700.0, 12.0, false)) + refs
        assertEquals(8.0, RefuelLogic.fullToFullConsumption(later)!!, 0.001)
    }

    @Test fun estimateDisplayRoundsToHalfLiter() {
        assertEquals(23.5, RefuelLogic.roundHalf(23.4), 0.001)
        assertEquals(23.0, RefuelLogic.roundHalf(23.2), 0.001)
        assertEquals(32.0, RefuelLogic.roundHalf(32.24), 0.001)
    }
}
