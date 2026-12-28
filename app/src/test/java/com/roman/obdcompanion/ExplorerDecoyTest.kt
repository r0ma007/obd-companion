package com.roman.obdcompanion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.9: the 2026-12-27 car lesson as tests. Engine counter bits
 * scored 0.88-0.92 in recording and failed live. These tests pin the
 * three defences: decoy gate in analysis, focused candidate packs,
 * and the random-order verify challenge.
 */
class ExplorerDecoyTest {

    private val aba = listOf(
        ExpSegment("A", 0, 5000), ExpSegment("X", 5000, 6000),
        ExpSegment("B", 6000, 11000), ExpSegment("X", 11000, 12000),
        ExpSegment("A", 12000, 17000))

    /** Samples every 500ms inside A/B segments from a byte generator. */
    private fun gen(cid: String, byteFor: (String, Int) -> List<Int>): List<ExpSample> {
        val out = mutableListOf<ExpSample>(); var n = 0
        for (seg in aba) {
            if (seg.state == "X") continue
            var t = seg.startMs + 100
            while (t < seg.endMs) { out += ExpSample(t, cid, byteFor(seg.state, n++)); t += 500 }
        }
        return out
    }

    @Test fun decoyCounterBitIsNotSaveable() {
        // Bit flips every 2 samples regardless of state: modes can
        // still differ by luck, but it moves inside segments.
        val s = gen("7E0:22E001") { _, n -> listOf((n / 2) % 2) }
        val ranked = ExperimentAnalysis.analyze(s, aba, "נעילה", "פתיחה")
        assertTrue("counter decoy must produce no candidate", ranked.isEmpty())
    }

    @Test fun mostlyStableButMovingBitRejected() {
        // 80% one value per segment, flipping in and out — the shape
        // of the real 81%-stability false positive.
        val s = gen("7E0:22E001") { state, n ->
            val base = if (state == "B") 1 else 0
            listOf(if (n % 5 == 4) 1 - base else base)
        }
        assertTrue(ExperimentAnalysis.analyze(s, aba).isEmpty())
    }

    @Test fun plantedTrueSignalFoundAndStill() {
        val s = gen("770:22B00A") { state, _ -> listOf(if (state == "B") 1 else 0) }
        val top = ExperimentAnalysis.analyze(s, aba, "נעילה", "פתיחה").first()
        assertEquals("770:22B00A", top.candidateId)
        assertEquals(0, top.withinFlips)
        assertTrue(top.score > 0.9)
    }

    @Test fun trueSignalBeatsDecoyInSameRecording() {
        val decoy = gen("7E0:22E001") { _, n -> listOf((n / 2) % 2, n % 251) }
        val truth = gen("770:22B00A") { state, _ -> listOf(if (state == "B") 1 else 0) }
        val ranked = ExperimentAnalysis.analyze(decoy + truth, aba)
        assertEquals("770:22B00A", ranked.first().candidateId)
        assertTrue(ranked.none { it.candidateId == "7E0:22E001" })
    }

    @Test fun doorPackExcludesEngineAndVin() {
        val (_, pack) = CandidatePacks.forQuestion("נעילת פתיחת דלת")
        assertTrue(pack.isNotEmpty())
        assertTrue(pack.none { it.header == "7E0" })
        assertTrue(pack.none { it.command.contains("F190") || it.command == "0902" })
        assertTrue(pack.size <= 4)
    }

    @Test fun unknownQuestionGetsStandardPackOnly() {
        val (_, pack) = CandidatePacks.forQuestion("משהו חדש")
        assertTrue(pack.all { it.header.isEmpty() })
    }

    @Test fun verifyChallengePassesWhenSignalFollows() {
        val ch = VerifyChallenge(steps = 5, seed = 42)
        while (!ch.done) {
            val target = ch.currentTarget()!!
            assertTrue(ch.confirm(if (target == "A") 0 else 1, 0, 1))
        }
        assertTrue(ch.passed)
        assertEquals(0, ch.failures)
    }

    @Test fun verifyChallengeFailsCounterThatIgnoresRequests() {
        val ch = VerifyChallenge(steps = 5, seed = 42)
        // A free-running bit stuck at 1 cannot satisfy an A request.
        while (!ch.done) ch.confirm(1, 0, 1)
        assertFalse(ch.passed)
        assertTrue(ch.failures > 0)
    }

    @Test fun contiguousExcursionCounterRejected() {
        // 80% mode with ONE contiguous excursion per segment: the
        // exact 0.92 shape from the car. Stability gate must catch it.
        val s = gen("7E0:22E001") { state, n ->
            val base = if (state == "B") 1 else 0
            listOf(if (n % 10 in 8..9) 1 - base else base)
        }
        assertTrue(ExperimentAnalysis.analyze(s, aba).isEmpty())
    }

    @Test fun trueSignalWithIsolatedGlitchAccepted() {
        // 90% stable, one isolated glitch sample per segment.
        val s = gen("770:22B00A") { state, n ->
            val base = if (state == "B") 1 else 0
            listOf(if (n % 10 == 5) 1 - base else base)
        }
        val ranked = ExperimentAnalysis.analyze(s, aba)
        assertTrue(ranked.isNotEmpty())
        assertEquals("770:22B00A", ranked.first().candidateId)
    }

    @Test fun verifySequenceHasBothStates() {
        for (seed in 1L..20L) {
            val ch = VerifyChallenge(steps = 5, seed = seed)
            assertTrue("A" in ch.sequence && "B" in ch.sequence)
        }
    }

}
