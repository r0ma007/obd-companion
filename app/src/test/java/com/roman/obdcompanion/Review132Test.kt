package com.roman.obdcompanion

import org.junit.Assert.*
import org.junit.Test

/** Regression tests for the neutral code review fixes + HA policy (v1.3.2). */
class Review132Test {

    // ---- header injection (review #1) ----
    @Test fun headerValidation() {
        assertNull(PidSafety.checkHeader(""))
        assertNull(PidSafety.checkHeader("7C6"))
        assertNull(PidSafety.checkHeader("7df"))
        assertNotNull(PidSafety.checkHeader("7C6\r04")) // smuggled clear-codes
        assertNotNull(PidSafety.checkHeader("7C6\n04"))
        assertNotNull(PidSafety.checkHeader("7C"))
        assertNotNull(PidSafety.checkHeader("7C6F"))
        assertNotNull(PidSafety.checkHeader("XYZ"))
    }

    @Test fun commandValidation() {
        assertNotNull(PidSafety.check("01"))       // too short for service 01
        assertNotNull(PidSafety.check("09"))
        assertNotNull(PidSafety.check("22B0"))     // too short for 22
        assertNull(PidSafety.check("012F"))
        assertNull(PidSafety.check("22B002"))
        assertNull(PidSafety.check("03"))
        assertNotNull(PidSafety.check("04"))       // clear codes blocked
        assertNotNull(PidSafety.check("012F\r04"))
        assertNotNull(PidSafety.check("ATZ"))      // adapter reset removed
        assertNull(PidSafety.check("ATAR"))
    }

    // ---- Formula (review #17) ----
    @Test fun formulaMissingByteIsNull() {
        assertNull(Formula.eval("E*0.5", listOf(1, 2)))
        assertEquals(5.0, Formula.eval("A+B", listOf(2, 3))!!, 1e-9)
    }

    @Test fun formulaDivZeroAndDepth() {
        assertNull(Formula.eval("A/0", listOf(1)))
        assertNull(Formula.eval("(".repeat(100) + "A" + ")".repeat(100), listOf(1)))
        assertNull(Formula.eval("-".repeat(100) + "A", listOf(1)))
        assertNull(Formula.eval("A+".repeat(150) + "A", listOf(1))) // length cap
    }

    // ---- classify NRC service match (review #15) ----
    @Test fun classifyNrcNeedsServiceMatch() {
        // 0x7F inside a positive payload is data, not NRC.
        val (cls, _) = PidUtil.classify("22B002", "62B0027F31")
        assertEquals("POSITIVE", cls)
        val (cls2, _) = PidUtil.classify("22B00A", "7F2231")
        assertEquals("NRC31", cls2)
    }

    @Test fun payloadShortCommandNoCrash() {
        assertNull(PidUtil.payload("01", "410D00"))
        assertNull(PidUtil.payload("", "410D00"))
    }

    // ---- DTC parsing (review #14) ----
    @Test fun dtcParse() {
        assertEquals(emptyList<String>(), Elm.parseDtcBytes(listOf(0x43, 0x00, 0x43, 0x00), 0x03))
        assertEquals(listOf("P0420"), Elm.parseDtcBytes(listOf(0x43, 0x01, 0x04, 0x20), 0x03))
        assertNull(Elm.parseDtcBytes(emptyList(), 0x03)) // not read != no codes
        // Code byte equal to expect (0x43) inside a code must not split:
        // B0343 = bytes 0x83 0x43, count=1.
        assertEquals(listOf("B0343"), Elm.parseDtcBytes(listOf(0x43, 0x01, 0x83, 0x43), 0x03))
        // Two ECUs, one with a code, one empty.
        assertEquals(listOf("P0301"),
            Elm.parseDtcBytes(listOf(0x43, 0x01, 0x03, 0x01, 0x43, 0x00), 0x03))
    }

    // ---- cluster bounds (review #23) ----
    @Test fun clusterBounds() {
        fun data(fuelByte: Int, odo: Int) = listOf(0, 0, 0, 0, fuelByte, 0,
            (odo shr 16) and 0xFF, (odo shr 8) and 0xFF, odo and 0xFF)
        assertEquals(0.0, Elm.clusterValues(data(0, 41156), 47.0).fuelLiters!!, 1e-9) // near-empty is real
        assertNull(Elm.clusterValues(data(0xFF, 41156), 47.0).fuelLiters)             // 0xFF invalid
        assertEquals(50.0, Elm.clusterValues(data(60, 50), 47.0).odometerKm!!, 1e-9)  // new car
        assertEquals(100.0, Elm.clusterFuelUpdate(55.0, 47.0, false).pct, 1e-9)        // clamped
    }

    @Test fun smootherRejectsNaN() {
        val sm = FuelSmoother()
        assertEquals(20.0, sm.onReading(20.0, 0.0), 1e-9)
        assertEquals(20.0, sm.onReading(Double.NaN, 0.0), 1e-9)
        assertEquals(20.0, sm.onReading(-5.0, 0.0), 1e-9)
        assertTrue(sm.onReading(19.5, 0.0).isFinite())
    }

    @Test fun sanitizeMasksVin() {
        assertFalse(AppLog.sanitize("vin KM8K3CA5XNU000001 end").contains("KM8K3CA5"))
        val hexVin = "KM8K3CA5XNU000001".map { "%02X".format(it.code) }.joinToString("")
        assertFalse(AppLog.sanitize("490201$hexVin").contains(hexVin))
    }

    // ---- HA send policy (v1.5.1 simple: 5 min + change, final, test) ----
    private val now = 1_700_000_000_000L
    @Test fun haPeriodicPolicy() {
        val r = HaLogic.Reason.PERIODIC
        assertTrue(HaLogic.decideSend(r, null, null, 0, 27.5, 41156.0, now))
        assertFalse(HaLogic.decideSend(r, 27.5, 41156.0, now, 27.5, 41156.0, now + 3_600_000))
        assertFalse(HaLogic.decideSend(r, 27.5, 41156.0, now, 27.0, 41161.0, now + 60_000))
        assertTrue(HaLogic.decideSend(r, 27.5, 41156.0, now, 27.0, 41161.0, now + 5 * 60_000))
    }

    @Test fun haFinalAndTestPolicy() {
        assertFalse(HaLogic.decideSend(HaLogic.Reason.FINAL, 27.5, 41156.0, now, 27.5, 41156.0, now))
        assertTrue(HaLogic.decideSend(HaLogic.Reason.FINAL, 27.5, 41156.0, now, 27.5, 41157.0, now))
        assertTrue(HaLogic.decideSend(HaLogic.Reason.TEST, 27.5, 41156.0, now, 27.5, 41156.0, now))
        assertFalse(HaLogic.decideSend(HaLogic.Reason.TEST, 27.5, 41156.0, now, null, 41156.0, now))
    }

    @Test fun haRetryBackoff() {
        assertEquals(60_000L, HaLogic.retryDelayMs(1))
        assertEquals(120_000L, HaLogic.retryDelayMs(2))
        assertEquals(300_000L, HaLogic.retryDelayMs(3))
        assertEquals(900_000L, HaLogic.retryDelayMs(9))
        assertFalse(HaLogic.retryDue(1, now, now + 30_000))
        assertTrue(HaLogic.retryDue(1, now, now + 61_000))
        assertTrue(HaLogic.retryDue(0, 0, now))
    }
}
