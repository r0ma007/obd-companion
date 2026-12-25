package com.roman.obdcompanion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests from the real diagnostic log shared from Roman's
 * Kona on 2026-12-19 (v1.1): ISO-TP cluster replies were misparsed
 * and the receive-filter restore (bare ATCRA) froze standard PIDs.
 */
class ElmParsingTest {

    // Exact cluster reply from the car log.
    private val clusterResp = "00F 0:62B002E00000 1:003BB000A0A200 2:0000AAAAAAAAAA  >"

    @Test
    fun isoTpClusterPayloadReassembled() {
        val data = Elm.parseCluster(clusterResp)
        assertEquals(
            listOf(0xE0, 0x00, 0x00, 0x00, 0x3B, 0xB0, 0x00, 0xA0, 0xA2, 0x00, 0x00, 0x00),
            data
        )
        val values = Elm.clusterValues(data!!, tankLiters = 47.0)
        assertEquals(29.5, values.fuelLiters!!, 0.001)
        assertEquals(41122.0, values.odometerKm!!, 0.001)
    }

    @Test
    fun isoTpSpacedFramesReassembled() {
        val spaced = "00F 0: 62 B0 02 E0 00 00 1: 00 3B B0 00 A0 A2 00 " +
            "2: 00 00 AA AA AA AA AA >"
        assertEquals(Elm.parseCluster(clusterResp), Elm.parseCluster(spaced))
    }

    @Test
    fun clusterFuelByteFFRejectedOdometerKept() {
        // Later in the same log the fuel byte reads 0xFF; odometer stays valid.
        val resp = "00F 0:62B002E00000 1:00FF9900A0AF00 2:0000AAAAAAAAAA  >"
        val values = Elm.clusterValues(Elm.parseCluster(resp)!!, tankLiters = 47.0)
        assertNull(values.fuelLiters)
        assertEquals(41135.0, values.odometerKm!!, 0.001)
    }

    @Test
    fun explorerPayloadUsesReassembledBytes() {
        val payload = PidUtil.payload("22B002", clusterResp)
        assertEquals(0x3B, payload!![4]) // E: fuel byte, formula E*0.5 = 29.5 L
        assertEquals("POSITIVE", PidUtil.classify("22B002", clusterResp).first)
    }

    @Test
    fun plainResponsesUnchanged() {
        assertEquals(listOf(0x41, 0x0D, 0x00), Elm.hexBytes("410D00  >"))
        assertEquals(listOf(0), Elm.parsePidResponse("410D00  >", 0x0D))
        // Multi-ECU bitmap reply from the log: first ECU wins.
        val bitmap = Elm.parsePidResponse(
            "SEARCHING... 4100B63EA813 410080000001  >", 0x00
        )
        assertEquals(listOf(0xB6, 0x3E, 0xA8, 0x13), bitmap)
        assertEquals(listOf(0x43, 0x00, 0x43, 0x00), Elm.hexBytes("4300 4300  >"))
        assertTrue(Elm.hexBytes("NO DATA  >").isEmpty())
        assertEquals("NRC31", PidUtil.classify("22B00A", "7F2231  >").first)
        assertEquals(listOf(0x14, 0x50), Elm.parsePidResponse("410C1450  >", 0x0C))
    }

    @Test
    fun multiEcuBitmapUnionBothOrders() {
        // Real replies from the 2026-12-20 car log: the sparse ECU
        // answered first, and reading only its bitmap truncated the
        // supported list at 0x41 (no 42/5E/67 polling that session).
        val sparseFirst = Elm.bitmapPids(0x00, "SEARCHING... 410080000001 4100B63EA813  >") +
            Elm.bitmapPids(0x20, "412000018001 4120A005B011  >") +
            Elm.bitmapPids(0x40, "414080000000 4140FED08C05  >")
        // Same ECUs, rich one first (2026-12-19 log order).
        val richFirst = Elm.bitmapPids(0x00, "SEARCHING... 4100B63EA813 410080000001  >") +
            Elm.bitmapPids(0x20, "4120A005B011 412000018001  >") +
            Elm.bitmapPids(0x40, "4140FED08C05 414080000000  >")
        assertEquals(richFirst, sparseFirst)
        // The PIDs that were lost: voltage, fuel rate, next bitmap.
        assertTrue(0x42 in sparseFirst)
        assertTrue(0x5E in sparseFirst)
        assertTrue(0x60 in sparseFirst)
        assertTrue(0x0C in sparseFirst && 0x0D in sparseFirst)
        assertTrue(0x2F !in sparseFirst) // no standard fuel level on this car
        assertTrue(0x05 !in sparseFirst) // no standard coolant either
        // 67 comes from the 0160 bitmap, reachable only via the 60 bit.
        assertTrue(0x67 in Elm.bitmapPids(0x60, "416002000001  >"))
    }

    @Test
    fun clusterFuelPercentFollowsLitersEveryRead() {
        // v1.2 bug: percent was set only on the first cluster read and
        // froze while the liters kept moving. First read of a session
        // runs the existing refuel check; later reads only refresh the
        // displayed percent (in step with the liters) and must not
        // touch the refuel baseline.
        val first = Elm.clusterFuelUpdate(29.5, sensorFullLiters = 47.2, firstFuelThisSession = true)
        assertEquals(29.5 / 47.2 * 100.0, first.pct, 0.001)
        assertTrue(first.runRefuelCheck)
        val later = Elm.clusterFuelUpdate(27.0, sensorFullLiters = 47.2, firstFuelThisSession = false)
        assertEquals(27.0 / 47.2 * 100.0, later.pct, 0.001)
        assertTrue(!later.runRefuelCheck)
        // Percent is of sender-full (v1.8.2): pct * sensorFull / 100 == liters.
        assertEquals(27.0, later.pct * 47.2 / 100.0, 0.001)
    }

    @Test
    fun coolant67FallbackParsing() {
        assertEquals(90.0, Elm.parseCoolant67(listOf(0x01, 0x82))!!, 0.001)
        assertEquals(50.0, Elm.parseCoolant67(listOf(0x02, 0x00, 0x5A))!!, 0.001)
        assertEquals(90.0, Elm.parseCoolant67(listOf(0x00, 0x82))!!, 0.001)
        assertNull(Elm.parseCoolant67(emptyList()))
        assertNull(Elm.parseCoolant67(listOf(0x01)))
    }

    @Test
    fun atarAllowedBareAtcraBlocked() {
        assertNull(PidSafety.check("ATAR"))
        assertNull(PidSafety.check("ATCRA7CE"))
        assertNull(PidSafety.check("ATSH7C6"))
        assertTrue(PidSafety.check("ATCRA") != null)
    }

    @Test
    fun demoReceiveFilterRegression() {
        // Old v1.1 flow: bare ATCRA is rejected, filter stays on the
        // cluster, and standard PIDs are blocked afterwards.
        DemoElm.reset()
        DemoElm.cmd("ATSH7C6"); DemoElm.cmd("ATCRA7CE")
        assertTrue(DemoElm.cmd("22B002").contains("62B002"))
        assertTrue(DemoElm.cmd("ATCRA").contains("?"))
        DemoElm.cmd("ATSH7DF")
        assertTrue(DemoElm.cmd("010D").contains("NO DATA"))
        // v1.2 flow: ATAR clears the filter, standard PIDs answer again.
        DemoElm.cmd("ATAR")
        assertTrue(DemoElm.cmd("010D").contains("410D"))
        assertTrue(DemoElm.cmd("010C").contains("410C"))
        DemoElm.reset()
    }
}
