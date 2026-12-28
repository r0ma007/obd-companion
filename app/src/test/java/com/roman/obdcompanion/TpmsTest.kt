package com.roman.obdcompanion

import org.junit.Assert.*
import org.junit.Test

class TpmsTest {
    // Payload after 62 C0 0B echo; Torque letters A=payload[0].
    // FL E=160 (32 PSI) F=70 (20C), FR I=165 (33) J=71 (21),
    // RR M=155 (31) N=69 (19), RL Q=150 (30) R=68 (18).
    private val payload = listOf(
        0, 0, 0, 0, 160, 70, 0, 0, 165, 71, 0, 0, 155, 69, 0, 0, 150, 68)

    @Test fun decodeTemporaryOrder() {
        val w = Tpms.decode(payload)!!
        assertEquals(4, w.size)
        assertEquals("קדמי שמאלי", w[0].label)
        assertEquals(32.0, w[0].psi, 0.001); assertEquals(20, w[0].tempC)
        assertEquals(2.206, w[0].bar, 0.001)
        assertEquals(33.0, w[1].psi, 0.001); assertEquals(21, w[1].tempC)
        assertEquals("אחורי ימני", w[2].label)
        assertEquals(31.0, w[2].psi, 0.001); assertEquals(19, w[2].tempC)
        assertEquals("אחורי שמאלי", w[3].label)
        assertEquals(30.0, w[3].psi, 0.001); assertEquals(18, w[3].tempC)
        assertFalse(Tpms.allSleeping(w))
    }

    @Test fun shortPayloadIsNull() {
        assertNull(Tpms.decode(payload.take(17)))
        assertNull(Tpms.decode(emptyList()))
    }

    @Test fun mode21Payload() {
        // Mode 21 payload starts after the 61 A0 echo.
        val p = PidUtil.payload("21A0", "61 A0 01 02 03")!!
        assertEquals(listOf(1, 2, 3), p)
    }

    @Test fun savedWheelsRoundTrip() {
        val w = Tpms.decode(payload)!!
        val back = Tpms.decodeSaved(Tpms.encode(w))!!
        assertEquals(w.map { it.psi }, back.map { it.psi })
        assertEquals(w.map { it.tempC }, back.map { it.tempC })
        assertEquals(w.map { it.label }, back.map { it.label })
        assertNull(Tpms.decodeSaved(""))
        assertNull(Tpms.decodeSaved("32,20;31,19"))
    }

    @Test fun sleepingZeros() {
        val w = Tpms.decode(List(18) { 0 })!!
        assertTrue(Tpms.allSleeping(w))
        assertEquals(-50, w[0].tempC)
    }
}
