package com.roman.obdcompanion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StatusPidsTest {
    @Test fun oilTempDecode() {
        val p = MutableList(40) { 0 }
        p[34] = 135 // 135*0.75-48 = 53.25, Roman's warm reading ~53C
        assertEquals(53.25, StatusPids.oilTempC(p)!!, 0.01)
        assertNull(StatusPids.oilTempC(listOf(1, 2, 3)))
    }

    @Test fun climateDecode() {
        // Roman 2026-12-28: inside 21.0, outside 16.5.
        val p = listOf(0x7E, 0x10, 0x06, 0x68, 0xFF, 122, 113, 0x57)
        val (inside, outside) = StatusPids.climateC(p)!!
        assertEquals(21.0, inside, 0.01)
        assertEquals(16.5, outside, 0.01)
        assertNull(StatusPids.climateC(listOf(1, 2)))
    }

    @Test fun disprovenDoorsAreRawOnly() {
        val doors = StatusPids.experimental.filter {
            it.command in listOf("22BC03", "22BC04", "22B008", "22B009")
        }
        assertEquals(4, doors.size)
        for (c in doors) {
            assertTrue(c.label, c.label.contains("נפסל"))
            // Decode must be raw bits, never a door-state sentence.
            val text = c.decode(listOf(0xFF, 0xEE, 0x74, 0x73, 0x00, 0x62))!!
            assertTrue(text, text.all { it in "01 " })
        }
    }

    @Test fun experimentalAreReadOnlyAndBounded() {
        assertTrue(StatusPids.experimental.size in 60..75)
        for (c in StatusPids.experimental) {
            val service = c.command.take(2)
            assertTrue(c.label, service in listOf("01", "21", "22"))
            assertTrue(c.label, c.header.matches(Regex("[0-9A-F]{3}")))
        }
    }

    @Test fun lightsBitGuess() {
        val p = MutableList(10) { 0 }
        p[6] = 0x01 // bit 55 = byte6 LSB (MSB-first payload bits)
        p[7] = 0x01 // bit 63 = byte7 bit0
        assertEquals(1, StatusPids.bit(p, 55))
        assertEquals(1, StatusPids.bit(p, 63))
        assertEquals(0, StatusPids.bit(p, 54))
        val lights = StatusPids.experimental.first { it.command == "22BC09" }
        assertEquals("גבוה 1 · נמוך 1", lights.decode(p))
    }

    @Test fun standardPidDecodes() {
        fun cand(cmd: String) = StatusPids.experimental.first { it.command == cmd }
        assertEquals("21°C", cand("010F").decode(listOf(61)))
        assertEquals("50%", cand("0111").decode(listOf(128)))
        assertEquals("101 kPa", cand("0133").decode(listOf(101)))
    }

    @Test fun snapshotHasVerifiedAndExperimental() {
        val json = StatusPids.snapshot("1.10.1", "2026-12-28T19:30:00",
            connected = true, demo = false,
            mapOf("גדישה גולמית" to "אין תשובה"), "AA BB",
            mapOf("oil_temp_c" to "58", "inside_temp_c" to null))
        assertTrue(json.contains("\"connected\": true"))
        assertTrue(json.contains("\"oil_temp_c\": \"58\""))
        // Unknown verified is null, never an empty string (v1.10.1).
        assertTrue(json.contains("\"inside_temp_c\": null"))
        assertTrue(json.contains("\"experimental\""))
        assertTrue(json.contains("נפסל"))
        // Unscanned candidates are explicit pending, not blank.
        assertTrue(json.contains("\"state\": \"pending\""))
        assertTrue(json.contains("\"responds\": null"))
        assertTrue(json.contains("\"state\": \"no_response\""))
        assertTrue(!json.contains("\"value\": \"\""))
    }

    @Test fun snapshotTextSummaryPlusJson() {
        val text = StatusPids.snapshotText("1.10.1",
            "2026-12-28T19:30:00", connected = false, demo = false,
            mapOf("גדישה גולמית" to "11110011 · F3 FF E8"),
            "FF FF 00", mapOf("oil_temp_c" to "58"),
            listOf("שמן מנוע: 58°C"))
        assertTrue(text.contains("תמונת מצב OBD"))
        assertTrue(text.contains("לא מחובר"))
        assertTrue(text.contains("שמן מנוע: 58°C"))
        assertTrue(text.contains("✓ 11110011 · F3 FF E8"))
        assertTrue(text.contains("ממתינים לסריקה"))
        assertTrue(text.contains("JSON:"))
        assertTrue(text.contains("\"raw_hex\": \"F3 FF E8\""))
    }

    @Test fun mergeLiveOverPersistedAndAliases() {
        val persisted = StatusPids.parsePersisted(
            "אורות BC09 (ביט55 גבוה/63 נמוך?)\u0001גבוה 0 · 00 30\n" +
            "גדישה גולמית\u0001ישן")
        val merged = StatusPids.mergeValues(
            mapOf("גדישה גולמית" to "חדש"), persisted)
        assertEquals("חדש", merged["גדישה גולמית"])
        // Renamed (disproven) label keeps its last-known value.
        assertEquals("גבוה 0 · 00 30", merged.values.first {
            it.startsWith("גבוה") })
        assertEquals("F3 FF", StatusPids.rawHexOf("bits · F3 FF"))
        assertNull(StatusPids.rawHexOf("אין תשובה"))
    }
}
