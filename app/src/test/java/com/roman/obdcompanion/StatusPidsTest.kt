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

    @Test fun snapshot1114Decodes() {
        fun cand(cmd: String) = StatusPids.experimental.first { it.command == cmd }
        // TCM 01A4 real payload 2026-12-29 stopped: gear 1, clutch 102/98.
        val tcm = listOf(0xFF,0xFF,0xFF,0xC0,0x0B,0x14,0x00,0x2D,0,0,0,0x06,
            0x92,0x43,0x7C,0x0B,0x14,0x08,0x74,0xB8,0x11,0x08,0x07,0x01,0x01,
            0xF0,0xFD,0xC0,0xFF,0x00,0x47,0x00,0x45)
        assertEquals("הילוך 1→1 · מצמד 102/98°C", cand("2201A4").decode(tcm))
        // Bitmap lists, engine 0120 / 0160 / 0180 real values.
        assertEquals("21 23 2E 30 31 33 34 3C 40",
            cand("0120").decode(listOf(0xA0,0x05,0xB0,0x11)))
        assertEquals("67 80", cand("0160").decode(listOf(0x02,0,0,0x01)))
        assertEquals("9D", cand("0180").decode(listOf(0,0,0,0x08)))
        // BC06 brake byte, B003 voltage byte4, 019D scaling.
        assertTrue(cand("22BC06").decode(listOf(0xB4,0x80,0,0,0x2D))!!.contains("לחוץ"))
        assertTrue(cand("22BC06").decode(listOf(0xB4,0x80,0,0,0))!!.contains("משוחרר"))
        assertTrue(StatusPids.experimental.first { it.header=="7A0" && it.command=="22B003" }.decode(listOf(0x8F,0xC0,0,0,0xB2))!!.contains("14.2V"))
        assertEquals("0.14 גרם/שנ׳?", cand("019D").decode(listOf(0,7)))
    }

    @Test fun pendingAndDualEcuParsing() {
        // Smart-key 7F2278 responsePending before ISO-TP reply must
        // not shift the payload (real log 2026-12-29).
        val resp = "7F2278 011 0:62B0071E3FB8 1:0000E400007FFF 2:00000000AAAAAA  >"
        assertEquals(listOf(0x1E,0x3F,0xB8,0,0,0xE4),
            PidUtil.payload("22B007", resp)!!.take(6))
        // Dual-ECU bitmap: payload stops at second ECU echo.
        assertEquals(listOf(0xA0,0x05,0xB0,0x11),
            PidUtil.payload("0120", "4120A005B011 412000018001  >"))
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

    @Test fun promotedGearClutchBrakeEvaporator() {
        // Real 01A4 payload from 2026-12-29 08:08 log (gear 1->1,
        // clutch raw 0x54/0x4D -> 128/114 C).
        val p = listOf(0xFF,0xFF,0xFF,0xC0,0x0E,0x74,0x01,0x33,
            0x00,0x04,0xA6,0x0F,0x24,0x43,0x7C,0x0C,0x92,0x08,
            0x62,0xB7,0x0F,0x08,0x07,0x01,0x01,0xF0,0xFD,0xC0,
            0xFF,0x00,0x54,0x00,0x4D)
        val g = StatusPids.gearClutch(p)!!
        assertEquals(1, g.current); assertEquals(1, g.target)
        assertEquals(128.0, g.clutch1C, 0.01)
        assertEquals(114.0, g.clutch2C, 0.01)
        assertEquals(null, StatusPids.gearClutch(p.take(20)))
        assertEquals(true, StatusPids.brakePressed(
            listOf(0xB4,0x80,0,0,0x2D,0,0,0)))
        assertEquals(false, StatusPids.brakePressed(
            listOf(0xB4,0x80,0,0,0,0,0,0)))
        assertEquals(null, StatusPids.brakePressed(
            listOf(0xB4,0x80,0,0,0x11,0,0,0)))
        assertEquals(3.5, StatusPids.evaporatorC(
            listOf(0x7E,0x10,0x06,0x68,0xFF,0x7D,0x6D,0x57))!!, 0.01)
        // v1.11.7: 0 in P/R/N shown honestly as P/N (no selector
        // byte identified yet), 1-7 as digits, unknown as dash.
        assertEquals("P/N", StatusPids.gearLabel(0))
        assertEquals("1", StatusPids.gearLabel(1))
        assertEquals("7", StatusPids.gearLabel(7))
        assertEquals("—", StatusPids.gearLabel(null))
        assertEquals("—", StatusPids.gearLabel(8))
        assertEquals(0, StatusPids.clutchHeat(128.0))
        assertEquals(1, StatusPids.clutchHeat(140.0))
        assertEquals(2, StatusPids.clutchHeat(180.0))
    }

    @Test fun bitmapDisplayLabelsBothEcusAnyOrder() {
        val engine = listOf(0xA0,0x05,0xB0,0x11)
        val tcm = listOf(0x00,0x01,0x80,0x01)
        for (order in listOf(listOf(engine, tcm), listOf(tcm, engine))) {
            val (text, raw) = StatusPids.bitmapDisplay(0x20, order)!!
            assertTrue(text, text.startsWith("מנוע: 21 23 2E 30 31 33 34 3C 40"))
            assertTrue(text, text.contains("גיר: 30 31 40"))
            assertEquals(engine, raw)
        }
        // 0100 real replies 2026-12-29: engine B63EA813, TCM 80000001.
        val (text, _) = StatusPids.bitmapDisplay(0x00, listOf(
            listOf(0x80,0,0,0x01), listOf(0xB6,0x3E,0xA8,0x13)))!!
        assertTrue(text, text.contains("01 03 04 06 07 0B 0C 0D 0E 0F 11 13 15 1C 1F 20"))
        assertTrue(text, text.contains("גיר: 01 20"))
    }

    @Test fun snapshotShowsCandidateAgeAndStale() {
        val fresh = StatusPids.snapshotText("1.11.6", "2026-12-29T08:17:00",
            true, false, emptyMap(), "", candidatesAgeSec = 12)
        assertTrue(fresh, fresh.contains("עודכנו לפני 12 שנ׳"))
        assertTrue(fresh, fresh.contains("\"age_sec\": 12"))
        assertTrue(fresh, fresh.contains("\"stale\": false"))
        // 08:08 values shared again at 08:17 must read as old.
        val stale = StatusPids.snapshotText("1.11.6", "2026-12-29T08:17:00",
            true, false, emptyMap(), "", candidatesAgeSec = 540)
        assertTrue(stale, stale.contains("עודכנו לפני 9 דק׳ — לא סריקה טרייה"))
        assertTrue(stale, stale.contains("\"stale\": true"))
    }

    @Test fun compactValueAndBottomSection() {
        assertEquals("הילוך 1→1", StatusPids.compactValue(
            "הילוך 1→1 · FF FF FF C0"))
        assertEquals("אין תשובה", StatusPids.compactValue("אין תשובה"))
        assertEquals("ממתין…", StatusPids.compactValue(null))
        assertTrue(StatusPids.compactValue(
            "FF FF FF C0 0E 74 01 33 00").endsWith("…"))
        val doors = StatusPids.experimental.first { it.command == "22BC03" }
        assertTrue(StatusPids.isBottomCandidate(doors, "00 00"))
        val gear = StatusPids.experimental.first { it.command == "2201A4" }
        assertTrue(!StatusPids.isBottomCandidate(gear, "הילוך 1→1"))
        assertTrue(StatusPids.isBottomCandidate(gear, "אין תשובה"))
    }
}
