package com.roman.obdcompanion

import org.junit.Assert.*
import org.junit.Test

/** Summary log (v1.6.4): TX/RX gate, per-minute line, header, trim. */
class LogSummaryTest {

    @Test fun repeatedPidLinesSuppressedAfterFirstCycle() {
        val gate = LogSummary.TxRxGate()
        // First cycle after connect: raw.
        assertTrue(gate.shouldLog("010D", "410D00\r>", verbose = false))
        assertTrue(gate.shouldLog("010C", "410C1AF8\r>", verbose = false))
        // Every later cycle: suppressed, even with new values.
        repeat(100) {
            assertFalse(gate.shouldLog("010D", "410D2A\r>", verbose = false))
            assertFalse(gate.shouldLog("010C", "410C1B00\r>", verbose = false))
        }
        // Cluster sequence each cycle: first sighting only.
        assertTrue(gate.shouldLog("ATSH7C6", "OK\r>", verbose = false))
        assertTrue(gate.shouldLog("22B002", "00F 0:62B002E00000\r>", verbose = false))
        assertFalse(gate.shouldLog("ATSH7C6", "OK\r>", verbose = false))
        assertFalse(gate.shouldLog("22B002", "00F 0:62B002E10000\r>", verbose = false))
    }

    @Test fun errorTransitionsLoggedOnce() {
        val gate = LogSummary.TxRxGate()
        assertTrue(gate.shouldLog("010D", "410D00\r>", verbose = false))
        // Car sleeps: NO DATA transition is logged once...
        assertTrue(gate.shouldLog("010D", "NO DATA\r>", verbose = false))
        repeat(50) { assertFalse(gate.shouldLog("010D", "NO DATA\r>", verbose = false)) }
        // ...a different error kind is a new transition...
        assertTrue(gate.shouldLog("010D", "CAN ERROR\r>", verbose = false))
        assertFalse(gate.shouldLog("010D", "CAN ERROR\r>", verbose = false))
        // ...and recovery is logged once.
        assertTrue(gate.shouldLog("010D", "410D00\r>", verbose = false))
        assertFalse(gate.shouldLog("010D", "410D05\r>", verbose = false))
        // Empty reply (timeout) and UDS negative response count too.
        assertTrue(gate.shouldLog("010C", "", verbose = false))
        assertFalse(gate.shouldLog("010C", "", verbose = false))
        assertTrue(gate.shouldLog("22B002", "7F2231\r>", verbose = false))
        assertFalse(gate.shouldLog("22B002", "7F2231\r>", verbose = false))
    }

    @Test fun verboseLogsEverythingAndResetRestoresFirstCycle() {
        val gate = LogSummary.TxRxGate()
        repeat(10) { assertTrue(gate.shouldLog("010D", "410D00\r>", verbose = true)) }
        // Turning verbose off does not burst: state was tracked.
        assertFalse(gate.shouldLog("010D", "410D00\r>", verbose = false))
        // After a disconnect reset, the first cycle is raw again.
        gate.reset()
        assertTrue(gate.shouldLog("010D", "410D00\r>", verbose = false))
        assertFalse(gate.shouldLog("010D", "410D00\r>", verbose = false))
    }

    @Test fun responseStateClassification() {
        assertEquals("OK", LogSummary.responseState("410D00\r>"))
        assertEquals("OK", LogSummary.responseState("ELM327 v1.5\r>"))
        assertEquals("NO DATA", LogSummary.responseState("NO DATA\r>"))
        assertEquals("EMPTY", LogSummary.responseState(""))
        assertEquals("?", LogSummary.responseState("?\r>"))
        assertEquals("7F", LogSummary.responseState("7F 22 31\r>"))
    }

    @Test fun summaryLineOmitsMissingValues() {
        assertEquals(
            "Summary: speed 0-42 km/h, fuel 20.5L (43%), odo 41208km, " +
                "voltage 14.3V, coolant 87C",
            LogSummary.formatSummary(0.0, 42.0, 20.5, 43.0, 41208.0, 14.3, 87.0))
        assertEquals("Summary: speed 0 km/h, fuel 20.5L",
            LogSummary.formatSummary(0.0, 0.0, 20.5, null, null, null, null))
        assertNull(LogSummary.formatSummary(null, null, null, null, null, null, null))
    }

    @Test fun headerNamesVersionModeAndSize() {
        val h = LogSummary.header(
            versionName = "1.6.4", versionCode = 15, dateText = "2026-12-21 23:40",
            adapterLabel = "OBDII (classic)", pids = "0C 0D 42 5E 67",
            autoStartDiag = "הפעלה אוטומטית: מופעלת",
            verbose = false, bodyBytes = 12_288, bodyLines = 180)
        assertTrue(h.contains("1.6.4 (15)"))
        assertTrue(h.contains("2026-12-21 23:40"))
        assertTrue(h.contains("PIDs: 0C 0D 42 5E 67"))
        assertTrue(h.contains("summary"))
        assertTrue(h.contains("12 KB"))
        assertTrue(h.contains("180 lines"))
        val v = LogSummary.header("1.6.4", 15, "2026-12-21", "", "",
            "", verbose = true, bodyBytes = 0, bodyLines = 0)
        assertTrue(v.contains("verbose"))
        assertTrue(v.contains("not scanned yet"))
    }

    @Test fun trimOldHugeLogKeepsTailMarkerAndCrashStop() {
        val crash = "12-21 22:42:10 CRASH on main: RuntimeException: Failure from system"
        val stop = "12-21 14:49:24 Tracking stopped (auto_stop)"
        val filler = (1..4000).joinToString("\n") {
            "12-21 07:27:16 >> 010D << 410D00 line $it"
        }
        val old = "$crash\n$stop\n$filler\n12-21 23:18:47 Tracking started (demo=false)"
        assertTrue(old.toByteArray(Charsets.UTF_8).size > LogSummary.MAX_LOG_BYTES)
        val trimmed = LogSummary.trimToCap(old)
        assertTrue(trimmed.toByteArray(Charsets.UTF_8).size <= LogSummary.MAX_LOG_BYTES)
        assertTrue(trimmed.startsWith("[log trimmed"))
        // Last crash/stop survive even though they were at the top.
        assertTrue(trimmed.contains(crash))
        assertTrue(trimmed.contains(stop))
        // Newest line survives; oldest filler does not.
        assertTrue(trimmed.contains("Tracking started"))
        assertFalse(trimmed.contains("line 1\n"))
        // A log already under the cap is untouched.
        val small = "a\nb\nc"
        assertEquals(small, LogSummary.trimToCap(small))
    }

    @Test fun sanitizeStillMasksMacUrlVin() {
        // Fixtures are invented, never a real adapter/webhook.
        val line = "adapter AA:BB:CC:DD:EE:FF url https://example.invalid/hook " +
            "vin KM8K3CA5XNU000001"
        val clean = AppLog.sanitize(line)
        assertFalse(clean.contains("AA:BB:CC:DD:EE:FF"))
        assertFalse(clean.contains("example.invalid"))
        assertFalse(clean.contains("KM8K3CA5XNU000001"))
        assertTrue(clean.contains("[mac]"))
        assertTrue(clean.contains("[url]"))
        assertTrue(clean.contains("[vin]"))
    }
}
