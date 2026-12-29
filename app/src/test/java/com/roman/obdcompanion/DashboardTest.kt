package com.roman.obdcompanion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardTest {
    @Test fun boostFromMapMinusBaro() {
        assertEquals(50.0, DashboardLogic.boostKpa(151.0, 101.0)!!, 0.01)
        assertEquals(-60.0, DashboardLogic.boostKpa(41.0, 101.0)!!, 0.01)
        assertNull(DashboardLogic.boostKpa(null, 101.0))
        assertNull(DashboardLogic.boostKpa(151.0, null))
    }

    @Test fun batteryInference() {
        assertEquals(DashboardLogic.Battery.CHARGING,
            DashboardLogic.batteryState(14.2, 800.0))
        assertEquals(DashboardLogic.Battery.WEAK_CHARGE,
            DashboardLogic.batteryState(12.3, 800.0))
        assertEquals(DashboardLogic.Battery.OK_OFF,
            DashboardLogic.batteryState(12.6, 0.0))
        assertEquals(DashboardLogic.Battery.LOW_OFF,
            DashboardLogic.batteryState(12.2, null))
        assertEquals(DashboardLogic.Battery.FLAT,
            DashboardLogic.batteryState(11.5, null))
        assertEquals(DashboardLogic.Battery.UNKNOWN,
            DashboardLogic.batteryState(null, 800.0))
        assertEquals(1.0, DashboardLogic.batteryFill(14.2)!!, 0.01)
        assertEquals(0.5, DashboardLogic.batteryFill(12.3)!!, 0.01)
        assertNull(DashboardLogic.batteryFill(null))
    }

    @Test fun rangeOnlyFromRealConsumption() {
        assertEquals(500.0, DashboardLogic.rangeKm(40.0, 8.0)!!, 0.01)
        assertNull(DashboardLogic.rangeKm(40.0, null))
        assertNull(DashboardLogic.rangeKm(null, 8.0))
        assertEquals(53.0, DashboardLogic.kmSinceRefuel(41399.0, 41346.0)!!, 0.01)
        assertNull(DashboardLogic.kmSinceRefuel(41399.0, null))
        assertNull(DashboardLogic.kmSinceRefuel(100.0, 41346.0))
    }

    @Test fun changeTrackerRotatesColors() {
        val t = ChangeTracker(paletteSize = 3, holdMs = 3000)
        assertNull(t.observe("a", "1", 0))          // first sighting
        assertNull(t.observe("a", "1", 1000))       // unchanged
        assertEquals(0, t.observe("a", "2", 2000))  // change -> slot 0
        assertEquals(0, t.observe("a", "2", 3000))  // held
        assertNull(t.observe("a", "2", 6000))       // expired
        assertEquals(1, t.observe("a", "3", 7000))  // next color
        assertEquals(2, t.observe("b", "x", 7000).let {
            t.observe("b", "y", 7100) })            // rotation continues
        assertEquals(0, t.observe("a", "4", 8000))  // wraps
    }

    @Test fun rawLogBoundedAndRedacted() {
        RawObdLog.clear()
        RawObdLog.add("010C", "410C0FA0\r>", 1_000)
        RawObdLog.add("0902", "4902011122334455\r>", 2_000)
        val text = RawObdLog.text(3_000)
        assertTrue(text.contains(">> 010C"))
        assertTrue(text.contains("<< 410C0FA0"))
        assertTrue(text.contains("מוסתר"))
        assertTrue(!text.contains("1122334455"))
        // Age bound: 6 minutes later the old lines are gone.
        assertEquals("", RawObdLog.text(1_000 + 6 * 60_000))
        // Size bound.
        for (i in 0 until 4000) RawObdLog.add("010D", "410D00", 10_000L + i)
        assertTrue(RawObdLog.size(14_000) <= RawObdLog.MAX_LINES)
        RawObdLog.clear()
    }

    @Test fun abCompareFindsMovedBytes() {
        val a = mapOf(
            "אורות BC09 גולמי (לא עוקב אור גבוה — נפסל במבחן)" to
                "גבוה 0 · נמוך 0 · 00 00 00 30 00 00 00 00",
            "גדישה גולמית" to "11110011 · F3 FF E8",
            "גיר: טמפ׳ והילוך (אין תשובה ברכב)" to "אין תשובה")
        val b = mapOf(
            "אורות BC09 גולמי (לא עוקב אור גבוה — נפסל במבחן)" to
                "גבוה 1 · נמוך 0 · 00 00 00 30 00 00 01 00",
            "גדישה גולמית" to "11110011 · F3 FF E8",
            "גיר: טמפ׳ והילוך (אין תשובה ברכב)" to "אין תשובה")
        val diffs = StatusPids.compareSnapshots(a, b)
        assertEquals(1, diffs.size)
        assertEquals("22BC09", diffs[0].command)
        assertEquals(listOf("בייט 6: היה 00, עכשיו 01"), diffs[0].changes)
        assertTrue(StatusPids.compareSnapshots(a, a).isEmpty())
        assertEquals(listOf(1, 3),
            StatusPids.changedByteIndices(listOf(1, 2, 3), listOf(1, 9, 3, 4)))
    }

    @Test fun candidatesHaveHistoryAndRecheckSet() {
        // v1.11.0: all past candidates kept with history labels,
        // plus cluster siblings, BCM neighbours, unused standard PIDs.
        assertTrue(StatusPids.experimental.size in 60..75)
        for (c in StatusPids.experimental) {
            assertTrue(c.label, c.history.isNotBlank())
            assertTrue(c.label, c.command.take(2) in listOf("01", "21", "22"))
        }
        val commands = StatusPids.experimental.map { it.header + it.command }
        for (expected in listOf("7C622B001", "7C622B003", "77022BC01",
            "77022BC02", "77022BC05", "77022BC06", "7DF0104", "7DF013C",
            "77022BC03", "77022BC09", "7E12201A0")) {
            assertTrue(expected, expected in commands)
        }
        val bc03 = StatusPids.experimental.first { it.command == "22BC03" }
        assertTrue(bc03.history.contains("נפסל"))
    }

    @Test fun snapshotIncludesHistoryAndRawLog() {
        val text = StatusPids.snapshotText("1.11.0",
            "2026-12-28T19:40:00", connected = true, demo = false,
            mapOf("גדישה גולמית" to "11110011 · F3 FF"),
            "FF FF", mapOf("boost_kpa" to "50"),
            listOf("שמן מנוע: 58°C"),
            rawLog = "19:40:01.000 >> 010C\n19:40:01.100 << 410C0FA0")
        assertTrue(text.contains("\"history\":"))
        assertTrue(text.contains("[נפסל במבחן דלתות 28.12]"))
        assertTrue(text.contains("לוג גולמי"))
        assertTrue(text.contains(">> 010C"))
    }
}
