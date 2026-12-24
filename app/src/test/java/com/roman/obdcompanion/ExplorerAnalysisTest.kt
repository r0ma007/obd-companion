package com.roman.obdcompanion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.8 guided experiment: analysis, grouping, state machine, reset. */
class ExplorerAnalysisTest {

    private fun samples(cid: String, segments: List<ExpSegment>,
                        byteFor: (String) -> List<Int>): List<ExpSample> {
        val out = mutableListOf<ExpSample>()
        for (seg in segments) {
            if (seg.state == "X") continue
            var t = seg.startMs + 100
            while (t < seg.endMs) {
                out += ExpSample(t, cid, byteFor(seg.state))
                t += 500
            }
        }
        return out
    }

    private val aba = listOf(
        ExpSegment("A", 0, 5000), ExpSegment("X", 5000, 6000),
        ExpSegment("B", 6000, 11000), ExpSegment("X", 11000, 12000),
        ExpSegment("A", 12000, 17000))

    @Test fun toggleBitFoundWithEvidence() {
        // Byte 0 bit 0 toggles; byte 1 is a counter (noise).
        var tick = 0
        val s = samples("770:22B00A", aba) { state ->
            listOf(if (state == "B") 1 else 0, tick++ % 251)
        }
        val ranked = ExperimentAnalysis.analyze(s, aba, "סגורה", "פתוחה")
        assertTrue(ranked.isNotEmpty())
        val top = ranked.first()
        assertEquals(0, top.byteIndex)
        assertEquals(0, top.valueA); assertEquals(1, top.valueB)
        assertEquals(1, top.cyclesOk); assertEquals(1, top.cyclesTotal)
        assertTrue(top.score > 0.85)
        assertTrue(top.evidence.contains("סגורה"))
    }

    @Test fun byteAndBitsGroupedIntoOneSignal() {
        val s = samples("7C6:22B002", aba) { state ->
            listOf(if (state == "B") 0x04 else 0x00)
        }
        val ranked = ExperimentAnalysis.analyze(s, aba)
        // One signal for byte 0, not byte + 8 bits.
        assertEquals(1, ranked.count { it.byteIndex == 0 })
        assertEquals(2, ranked.first().bit)
    }

    @Test fun noFullCycleNoResult() {
        val ab = listOf(ExpSegment("A", 0, 5000), ExpSegment("B", 6000, 11000))
        val s = samples("770:22B00A", ab) { state -> listOf(if (state == "B") 1 else 0) }
        assertTrue(ExperimentAnalysis.analyze(s, ab).isEmpty())
    }

    @Test fun thinSegmentsRejected() {
        // Only one sample per segment: below the minimum.
        val s = listOf(
            ExpSample(100, "770:22B00A", listOf(0)),
            ExpSample(6100, "770:22B00A", listOf(1)),
            ExpSample(12100, "770:22B00A", listOf(0)))
        assertTrue(ExperimentAnalysis.analyze(s, aba).isEmpty())
    }

    @Test fun driftDoesNotWin() {
        var v = 0
        val s = samples("7E0:22E001", aba) { listOf(v++) }
        assertTrue(ExperimentAnalysis.analyze(s, aba).isEmpty())
    }

    @Test fun twoCyclesCounted() {
        val ababa = aba + listOf(
            ExpSegment("X", 17000, 18000), ExpSegment("B", 18000, 23000),
            ExpSegment("X", 23000, 24000), ExpSegment("A", 24000, 29000))
        val s = samples("770:22B00A", ababa) { state ->
            listOf(if (state == "B") 1 else 0)
        }
        val top = ExperimentAnalysis.analyze(s, ababa).first()
        assertEquals(2, top.cyclesOk)
        assertEquals(2, top.cyclesTotal)
    }

    @Test fun stateMachineFullCycle() {
        val exp = GuidedExperiment()
        assertTrue(exp.startBaseline(0))
        assertTrue(exp.stretchReady())
        assertTrue(exp.beginTransition(5000))
        assertTrue(exp.endTransition(6000))
        assertEquals(ExpPhase.SAMPLE_B, exp.phase)
        assertTrue(exp.stretchReady())
        assertTrue(exp.beginTransition(11000))
        assertTrue(exp.endTransition(12000))
        assertEquals(1, exp.cycles)
        assertEquals(ExpPhase.BASELINE_A, exp.phase)
        assertTrue(exp.stretchReady())
        assertTrue(exp.finish(17000))
        assertEquals(ExpPhase.DONE, exp.phase)
        // Transition segments are excluded state X.
        assertEquals(2, exp.segmentsSnapshot().count { it.state == "X" })
    }

    @Test fun resetClearsRankedAndEverything() {
        val exp = GuidedExperiment()
        exp.startBaseline(0)
        exp.addSample(ExpSample(100, "770:22B00A", listOf(0)))
        exp.ranked = listOf(RankedSignal("770:22B00A", 0, 0, 0.9, 0, 1, 1, 1, 9, "x"))
        exp.reset()
        assertEquals(ExpPhase.SETUP, exp.phase)
        assertTrue(exp.samplesSnapshot().isEmpty())
        assertTrue(exp.segmentsSnapshot().isEmpty())
        assertTrue(exp.events.isEmpty())
        assertTrue(exp.ranked.isEmpty())
        assertEquals(0, exp.cycles)
    }

    @Test fun invalidTransitionsRejected() {
        val exp = GuidedExperiment()
        assertTrue(!exp.beginTransition(0))
        assertTrue(!exp.endTransition(0))
        assertTrue(!exp.finish(0))
        exp.startBaseline(0)
        assertTrue(!exp.beginTransition(100)) // baseline not ready yet
    }
}
