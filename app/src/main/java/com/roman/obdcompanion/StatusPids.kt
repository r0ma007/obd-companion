package com.roman.obdcompanion

/**
 * Status-tab data (v1.9.1 candidates, verified/demoted in v1.10.0
 * after Roman's controlled car test 2026-12-28). Sources and
 * formulas in STATUS-PIDS.md. Payload = bytes after the
 * positive-response echo.
 *
 * Verified on Roman's Kona and shown on the car illustration:
 * TPMS (Tpms.kt), oil temperature, cabin/outside temperature.
 * Everything else is experimental and collapsed by default; the
 * door/lock/handbrake candidates were byte-identical across
 * locked / driver-door-open / driver-unlocked states, so they are
 * shown raw only and never as door state.
 */
data class StatusCandidate(
    val group: String,
    val label: String,
    val header: String,
    val command: String,
    /** Recheck history (v1.11.0): what past car tests showed, so
     *  a disproven candidate is rechecked knowingly, not blindly. */
    val history: String = "טרם נבדק",
    val decode: (List<Int>) -> String?
)

object StatusPids {
    // --- verified decoders (shown on the car) ---

    /** Pelican Kona: 7E0 22E001 byte 34, val*0.75-48 C. Read
     *  29-53 C across cold/warm checks, plausible vs coolant. */
    fun oilTempC(p: List<Int>): Double? =
        if (p.size > 34) p[34] * 0.75 - 48 else null

    /** Pelican Kona climate: 7B3 220100 byte5 inside, byte6
     *  outside, val/2-40 C. Read 21.0/16.5 C on 2026-12-28. */
    fun climateC(p: List<Int>): Pair<Double, Double>? =
        if (p.size > 6) (p[5] / 2.0 - 40) to (p[6] / 2.0 - 40) else null

    /** Evaporator (v1.11.6): same climate payload, byte7 /2-40.
     *  Stable 3.0-3.5 C across two drives with AC on; AC-off
     *  rise still to confirm, so UI labels it plainly. */
    fun evaporatorC(p: List<Int>): Double? =
        if (p.size > 7) p[7] / 2.0 - 40 else null

    data class GearClutch(val current: Int, val target: Int,
                          val clutch1C: Double, val clutch2C: Double)

    /** TCM 7E1 2201A4 (verified 2026-12-29, two drives): gear
     *  current/target bytes 23/24 low nibble (1 standstill, 2 at
     *  ~10 km/h, 3 at ~27); clutch temps bytes 29-32 as two
     *  u16 *2-40 C (92-104 C first drive, 128/114 C stop-and-go
     *  later — modeled dry-clutch temps, rise is plausible). */
    fun gearClutch(p: List<Int>): GearClutch? {
        if (p.size <= 32) return null
        val cur = p[23] and 15; val tgt = p[24] and 15
        if (cur !in 0..8 || tgt !in 0..8) return null
        fun temp(i: Int) = ((p[i] shl 8) or p[i + 1]) * 2.0 - 40
        val c1 = temp(29); val c2 = temp(31)
        if (c1 !in -40.0..320.0 || c2 !in -40.0..320.0) return null
        return GearClutch(cur, tgt, c1, c2)
    }

    /** Gear display (v1.11.7): bytes 23/24 give 1-7 in D and 0
     *  in P (Roman screenshot 2026-12-29 16:18); R/N also show 0,
     *  and no P/R/N raw sample exists yet to identify a selector
     *  byte, so 0 is shown honestly as P/N, never invented as P.
     *  A/B P->R->N->D snapshot will identify the selector byte. */
    fun gearLabel(g: Int?): String = when {
        g == null -> "—"
        g == 0 -> "P/N"
        g in 1..7 -> g.toString()
        else -> "—"
    }

    /** Brake switch 770 22BC06 byte4: 0x2D pressed (standstill,
     *  every sample), 0x00 released (driving). Other = unknown. */
    fun brakePressed(p: List<Int>): Boolean? = when {
        p.size <= 4 -> null
        p[4] == 0x2D -> true
        p[4] == 0 -> false
        else -> null
    }

    /** Clutch heat level for UI color (app guidance, not a
     *  Hyundai threshold): 0 normal, 1 hot, 2 very hot. Dry DCT
     *  modeled temps pass 140 C in creep; cluster overheat
     *  warnings come far higher, so warn early but calmly. */
    fun clutchHeat(c: Double?): Int = when {
        c == null -> 0
        c >= 180 -> 2
        c >= 140 -> 1
        else -> 0
    }

    const val OIL_HEADER = "7E0"; const val OIL_COMMAND = "22E001"
    const val CLIMATE_HEADER = "7B3"; const val CLIMATE_COMMAND = "220100"

    // --- experimental only (collapsed, raw) ---

    val experimental: List<StatusCandidate> = listOf(
        // Boost raw bits: not verified enough to decode/show as data.
        StatusCandidate("מנוע", "גדישה גולמית", "7E0", "22E003", "עונה גולמי, לא מפוענח") { p -> bits(p) },
        // Gear/DCT/steering gave no response on Roman's car.
        StatusCandidate("גיר", "גיר: טמפ׳ והילוך (NRC 31)", "7E1", "2201A0", "NRC 7F2231 requestOutOfRange (29.12), בלי סשן UDS") { p ->
            if (p.size > 21) "${p[13] - 40}°C · הילוך ${p[21]}" else null
        },
        StatusCandidate("גיר", "מצמד DCT 101 (NRC 31)", "7E1", "220101", "NRC 7F2231 requestOutOfRange (29.12), בלי סשן UDS") { p -> bits(p) },
        StatusCandidate("גיר", "מצמד DCT 102 (NRC 31)", "7E1", "220102", "NRC 7F2231 requestOutOfRange (29.12), בלי סשן UDS") { p -> bits(p) },
        StatusCandidate("הגה", "הגה 7D1 (NRC 31)", "7D1", "220104", "NRC 7F2231 requestOutOfRange (29.12)") { p -> bits(p) },
        // Disproven 2026-12-28: byte-identical in locked /
        // driver-open / driver-unlocked states. Raw only, never
        // presented as door/lock/handbrake state.
        StatusCandidate("גוף", "BC03 גולמי (לא עוקב דלתות — נפסל במבחן)", "770", "22BC03", "נפסל במבחן דלתות 28.12") { p -> bits(p) },
        StatusCandidate("גוף", "BC04 גולמי (לא עוקב נעילה — נפסל במבחן)", "770", "22BC04", "נפסל במבחן נעילה 28.12") { p -> bits(p) },
        StatusCandidate("גוף", "B008 גולמי (לא עוקב דלתות — נפסל במבחן)", "7A0", "22B008", "נפסל במבחן דלתות 28.12") { p -> bits(p) },
        StatusCandidate("גוף", "B009 גולמי (לא עוקב דלתות — נפסל במבחן)", "7A0", "22B009", "נפסל במבחן דלתות 28.12") { p -> bits(p) },
        // --- added 2026-12-28 at Roman's request: more suspects ---
        // OBDb Hyundai family (Venue/Sonata/Tucson): BCM lights
        // 770 22BC09, bit55 high beam, bit63 low beam (payload bits,
        // MSB-first). Unverified on Kona; toggle lights and watch.
        StatusCandidate("גוף", "אורות BC09 גולמי (לא עוקב אור גבוה — נפסל במבחן)", "770", "22BC09", "נפסל במבחן אור גבוה 28.12") { p ->
            if (p.size > 7) "גבוה ${bit(p, 55)} · נמוך ${bit(p, 63)}" else bits(p)
        },
        // Cluster payload already answers (fuel/odometer); raw bits
        // hunt for gear/seatbelt/lights the cluster must know.
        StatusCandidate("לוח", "לוח B002 גולמי (לא עוקב הילוך P/D — נפסל במבחן)", "7C6", "22B002", "נפסל כהילוך P/D 28.12") { p -> bits(p) },
        // Steering assist is 7D4 in opendbc Hyundai/Kia topology
        // (7D1 is brake control); same DID guess, raw.
        StatusCandidate("הגה", "הגה 7D4 (מודול חלופי, NRC 31)", "7D4", "220104", "NRC 7F2231 requestOutOfRange (29.12)") { p -> bits(p) },
        StatusCandidate("בלמים", "בלמים 7D1 גולמי (מתג בלם?, NRC 31)", "7D1", "220101", "NRC 7F2231 requestOutOfRange (29.12)") { p -> bits(p) },
        // Climate raw: AC compressor / blower bits hunt (same DID as
        // verified temps, first bytes raw).
        StatusCandidate("אקלים", "אקלים גולמי (מאייד בייט7)", "7B3", "220100", "בייט7 יציב 3.0-3.5°C בשתי נסיעות 29.12; מוצג בדשבורד, כיבוי מזגן לאימות סופי") { p ->
            evaporatorC(p)?.let { "מאייד %.1f°C".format(it) } ?: bits(p) },
        // Legacy Hyundai engine block 21 01 (OBDb Venue): MAP at
        // bits128-143 low-byte-first, /256 kPa. Guess on Kona.
        StatusCandidate("מנוע", "בלוק מנוע 2101 (MAP?, NRC 11)", "7E0", "2101", "NRC 7F2111 serviceNotSupported (29.12)") { p ->
            if (p.size > 17) "MAP? %.0f kPa".format((p[17] * 256 + p[16]) / 256.0)
            else bits(p)
        },
        // Standard PIDs not shown elsewhere: support unknown on
        // this car (05/2F/A6/10 absent), answering itself is data.
        StatusCandidate("מנוע", "טמפ׳ יניקה תקני 010F", "7DF", "010F", "אומת עונה 29.12") { p ->
            if (p.isNotEmpty()) "${p[0] - 40}°C" else null
        },
        StatusCandidate("מנוע", "מצערת תקני 0111", "7DF", "0111", "אומת עונה 29.12") { p ->
            if (p.isNotEmpty()) "%.0f%%".format(p[0] * 100.0 / 255) else null
        },
        StatusCandidate("מנוע", "MAP תקני 010B", "7DF", "010B", "אומת עונה 29.12") { p ->
            if (p.isNotEmpty()) "${p[0]} kPa" else null
        },
        StatusCandidate("מנוע", "ברומטרי תקני 0133", "7DF", "0133", "אומת עונה 29.12") { p ->
            if (p.isNotEmpty()) "${p[0]} kPa" else null
        },
        StatusCandidate("אקלים", "טמפ׳ סביבה תקני 0146", "7DF", "0146", "אומת עונה 29.12") { p ->
            if (p.isNotEmpty()) "${p[0] - 40}°C" else null
        },
        StatusCandidate("מנוע", "חום שמן תקני 015C", "7DF", "015C", "NO DATA אומת 29.12 — לא נתמך") { p ->
            if (p.isNotEmpty()) "${p[0] - 40}°C" else null
        },
        // --- recheck round v1.11.0 (Roman: check ALL candidates,
        // including past ones maybe not tested well enough) ---
        // Cluster siblings of B002: B001 answered zeros, B003 a
        // constant in the 2026-12-25 scan; watch them across
        // state changes (gear/seatbelt/lights) via A/B compare.
        StatusCandidate("לוח", "לוח B001 גולמי", "7C6", "22B001",
            "ענה אפסים 25.12; לבדוק מצב נהיגה/בלם יד A/B") { p -> bits(p) },
        StatusCandidate("לוח", "לוח B003 גולמי", "7C6", "22B003",
            "ענה קבוע 25.12; לבדוק מצב נהיגה/בלם יד A/B") { p -> bits(p) },
        // BCM BC family neighbours of the disproven BC03/04/09:
        // if door/lock/lights live anywhere in this module, a
        // neighbouring DID is the next suspect. Raw only.
        StatusCandidate("גוף", "BC01 גולמי (משפחת BCM)", "770", "22BC01",
            "חדש — שכן של BC03/04 שנפסלו") { p -> bits(p) },
        StatusCandidate("גוף", "BC02 גולמי (משפחת BCM)", "770", "22BC02",
            "חדש — שכן של BC03/04 שנפסלו") { p -> bits(p) },
        StatusCandidate("גוף", "BC05 איתותים? (עונה, פענוח לבדיקה)", "770", "22BC05",
            "עונה קבוע 7F1320 ב־29.12, לא זז בנסיעה; איתות רק ב־A/B") { p ->
            if (p.isNotEmpty()) "איתות? %02X".format(p[0]) else bits(p) },
        StatusCandidate("גוף", "BC06 בלם? (עונה, פענוח לבדיקה)", "770", "22BC06",
            "מאומת 29.12; בייט4=2D לחוץ בעמידה, 00 משוחרר בנסיעה; מוצג גם בדשבורד") { p ->
            brakePressed(p)?.let { "בלם ${if (it) "לחוץ" else "משוחרר"}" } ?: bits(p) },
        // Standard PIDs the car itself lists as supported
        // (IDEAS-OBD-CODES.md) but the app never used.
        StatusCandidate("מנוע", "עומס מנוע תקני 0104", "7DF", "0104",
            "אומת עונה 29.12") { p ->
            if (p.isNotEmpty()) "%.0f%%".format(p[0] * 100.0 / 255) else null
        },
        StatusCandidate("מנוע", "קידום הצתה תקני 010E", "7DF", "010E",
            "אומת עונה 29.12") { p ->
            if (p.isNotEmpty()) "%.1f°".format(p[0] / 2.0 - 64) else null
        },
        StatusCandidate("מנוע", "תיקון דלק קצר 0106", "7DF", "0106",
            "אומת עונה 29.12") { p ->
            if (p.isNotEmpty()) "%.1f%%".format((p[0] - 128) * 100.0 / 128) else null
        },
        StatusCandidate("מנוע", "תיקון דלק ארוך 0107", "7DF", "0107",
            "אומת עונה 29.12") { p ->
            if (p.isNotEmpty()) "%.1f%%".format((p[0] - 128) * 100.0 / 128) else null
        },
        StatusCandidate("מנוע", "זמן מנוע תקני 011F", "7DF", "011F",
            "אומת עונה 29.12") { p ->
            if (p.size >= 2) "${p[0] * 256 + p[1]} שנ׳" else null
        },
        StatusCandidate("מנוע", "טמפ׳ קטליזטור 013C", "7DF", "013C",
            "אומת עונה 29.12") { p ->
            if (p.size >= 2) "%.0f°C".format((p[0] * 256 + p[1]) / 10.0 - 40) else null
        },
        StatusCandidate("מנוע", "עומס מוחלט 0143", "7DF", "0143",
            "אומת עונה 29.12") { p ->
            if (p.size >= 2) "%.0f%%".format((p[0] * 256 + p[1]) * 100.0 / 255) else null
        },
        StatusCandidate("מנוע", "מצב דוושה 0149", "7DF", "0149",
            "אומת עונה 29.12") { p ->
            if (p.isNotEmpty()) "%.0f%%".format(p[0] * 100.0 / 255) else null
        },
        // --- v1.11.4 research round (2026-12-29): OBDb/canair/
        // Car Scanner/4PDA/Torque HKMC. All read-only, default
        // session, no UDS 10 03. Key idea: legacy KWP 21xx mirrors
        // rejected 22 01xx blocks (21A0 TCM, 2101 ESC/MDPS).
        StatusCandidate("בלמים", "ESC 2101 גלגלים/הגה/בלם?", "7D1", "2101",
            "NRC 7F2111 serviceNotSupported ב־29.12 — 21xx סגור") { p ->
            if (p.size > 26) "גלגלים ${p[11]}/${p[12]}/${p[13]}/${p[14]} קמ\"ש · הגה %.1f°".format(
                ((p[25] shl 8) or p[26]).toShort() / 10.0) else bits(p) },
        StatusCandidate("הגה", "MDPS 2101 זווית הגה?", "7D4", "2101",
            "NRC 7F2121 busyRepeatRequest ב־29.12 — 21xx סגור") { p ->
            if (p.size > 4) "הגה %.1f°".format(
                ((p[3] shl 8) or p[4]).toShort() / 10.0) else bits(p) },
        StatusCandidate("הגה", "MDPS 220101 זווית הגה?", "7D4", "220101",
            "עונה 29.12; בייט11 לא זרם (קפץ ל־102/‎-64A), בייט2-3 חתום/10 מועמד זווית") { p ->
            if (p.size > 3) "זווית? %.1f°".format(
                ((p[2] shl 8) or p[3]).toShort() / 10.0) else bits(p) },
        StatusCandidate("גיר", "TCM 21A0 הילוך/טמפ׳ גיר?", "7E1", "21A0",
            "NRC 7F2111 serviceNotSupported ב־29.12 — 21xx סגור") { p ->
            if (p.size > 21) "בורר ${p[20]} · הילוך ${p[21]} · גיר ${p[13]-40}°C" else bits(p) },
        StatusCandidate("גיר", "TCM 21A4 DCT גולמי", "7E1", "21A4",
            "NRC 7F2111 serviceNotSupported ב־29.12 — 21xx סגור") { p -> bits(p) },
        StatusCandidate("גיר", "TCM 01A4 מצמדים/הילוך?", "7E1", "2201A4",
            "מאומת 29.12 בשתי נסיעות; הילוך בייט23/24, מצמד 92-140°C; 0 ב־P/R/N, בייט בורר טרם זוהה — A/B P→R→N→D; מוצג גם בדשבורד") { p ->
            gearClutch(p)?.let { "הילוך ${gearLabel(it.current)}→${gearLabel(it.target)} · מצמד %.0f/%.0f°C".format(it.clutch1C, it.clutch2C) } ?: bits(p) },
        StatusCandidate("גיר", "TCM 01A5 גולמי (לא הילוך)", "7E1", "2201A5",
            "עונה 29.12; בייט4/5 לא הילוך (18/63 בעמידה), כנראה מהירויות/מומנט") { p -> bits(p) },
        StatusCandidate("גוף", "BC07 תא מטען/מפשיר?", "770", "22BC07",
            "עונה קבוע ב־29.12 בנסיעה, לבדוק A/B") { p -> bits(p) },
        StatusCandidate("גוף", "BC08 איתותים?", "770", "22BC08",
            "עונה קבוע 0010 ב־29.12, לא איתות בנסיעה רגילה; A/B") { p -> bits(p) },
        StatusCandidate("גוף", "BC10 קוד אורות חוץ?", "770", "22BC10",
            "NRC 7F2231 ב־29.12 — לא קיים בקונה") { p ->
            if (p.isNotEmpty()) "אורות קוד ${p[0] shr 4}" else bits(p) },
        StatusCandidate("גוף", "B00D ידית אורות?", "7A0", "22B00D",
            "עונה קבוע FCFEFC00 01100200 ב־29.12; בייט4=01 מועמד AUTO, בייט0 לא ידית") { p ->
            if (p.size > 4) "ידית? בייט4=${p[4]}" else bits(p) },
        StatusCandidate("גוף", "B003 אור סביבה/מתח BCM?", "7A0", "22B003",
            "עונה 29.12; בייט4×0.08=14.2V תואם מתח, בייט0 קבוע לא מתח") { p ->
            if (p.size > 4) "מתח BCM? %.1fV".format(p[4] * 0.08) else bits(p) },
        StatusCandidate("גוף", "B005 שלט/ידית אורות?", "7A0", "22B005",
            "עונה קבוע 30 ב־29.12, אירועי שלט רק ב־A/B") { p -> bits(p) },
        StatusCandidate("גוף", "B006 דלת פתוחה בחניה?", "7A0", "22B006",
            "NRC 7F2231 ב־29.12 — לא קיים בקונה") { p -> bits(p) },
        StatusCandidate("בלמים", "EPB בלם יד חשמלי גולמי", "7D5", "22C101",
            "NO DATA ב־29.12 — אין EPB נגיש/מודול שקט") { p -> bits(p) },
        StatusCandidate("גוף", "מפתח חכם מצב נעילה?", "7A5", "22B007",
            "עונה קבוע 29.12, לעיתים 7F2278 pending לפני תשובה; נעילה ב־A/B") { p -> bits(p) },
        StatusCandidate("מנוע", "לחץ מסילת דלק GDI 0123", "7DF", "0123",
            "אומת 29.12: 79bar סרק, עד 160bar בעומס") { p ->
            if (p.size >= 2) "%.0f bar".format((p[0]*256+p[1]) * 10.0 / 100) else null },
        StatusCandidate("מנוע", "למבדה בפועל 0134", "7DF", "0134",
            "אומת 29.12: λ~0.97-1.00") { p ->
            if (p.size >= 2) "λ %.3f".format((p[0]*256+p[1]) * 2.0 / 65536) else null },
        StatusCandidate("מנוע", "למבדה מבוקש 0144", "7DF", "0144",
            "אומת 29.12: λ מבוקש 1.000") { p ->
            if (p.size >= 2) "λ %.3f".format((p[0]*256+p[1]) * 2.0 / 65536) else null },
        StatusCandidate("מנוע", "קצב דלק גרם/שנ׳ 019D", "7DF", "019D",
            "אומת 29.12; גולמי≈10×ליטר/שעה של 015E, לכן ÷50≈גרם/שנ׳") { p ->
            if (p.size >= 2) "%.2f גרם/שנ׳?".format((p[0]*256+p[1]) / 50.0) else null },
        StatusCandidate("אקלים", "לחץ מזגן/מאוורר E014?", "7E0", "22E014",
            "NRC 7F2222 conditionsNotCorrect ב־29.12") { p ->
            if (p.size > 14) "מזגן %.0f kPa".format(p[14] * 13.79) else bits(p) },
        StatusCandidate("מנוע", "מונה החטאות E01D?", "7E0", "22E01D",
            "NRC 7F2222 conditionsNotCorrect ב־29.12") { p -> bits(p) },
        StatusCandidate("מנוע", "E004 גולמי (לא נקישות)", "7E0", "22E004",
            "עונה 29.12; בייט21 קופץ 0-255, לא מונה נקישות") { p ->
            bits(p) },
        StatusCandidate("מנוע", "טורבו/וייסטגייט E021?", "7E0", "22E021",
            "NRC 7F2222 conditionsNotCorrect ב־29.12") { p -> bits(p) },
        StatusCandidate("מנוע", "מרחק עם MIL דלוק 0121", "7DF", "0121",
            "חדש 29.12 SAE, משלים 0131") { p ->
            if (p.size >= 2) "${p[0]*256+p[1]} ק״מ" else null },
        StatusCandidate("מנוע", "חימומים מאז איפוס 0130", "7DF", "0130",
            "חדש 29.12 SAE, משלים 0131") { p ->
            if (p.isNotEmpty()) "${p[0]}" else null },
        StatusCandidate("מנוע", "מפת תמיכה 0100", "7DF", "0100",
            "29.12: מנוע B63EA813 (01,03,04,06,07,0B,0C,0D,0E,0F,11,13,15,1C,1F,20) + גיר 80000001 (01,20); אין 05/10/2F/5C") { p -> bitmapList(0x00, p) },
        StatusCandidate("מנוע", "מפת תמיכה 0120", "7DF", "0120",
            "29.12: מנוע A005B011 + גיר 00018001 (שני ECU)") { p -> bitmapList(0x20, p) },
        StatusCandidate("מנוע", "מפת תמיכה 0140", "7DF", "0140",
            "29.12: מנוע FED08C05 + גיר 80000000") { p -> bitmapList(0x40, p) },
        StatusCandidate("מנוע", "מפת תמיכה 0160", "7DF", "0160",
            "29.12: רק 67 ו־80") { p -> bitmapList(0x60, p) },
        StatusCandidate("מנוע", "מפת תמיכה 0180", "7DF", "0180",
            "29.12: רק 9D") { p -> bitmapList(0x80, p) }
    )

    /** Live values win over persisted last-known (v1.10.1 share
     *  must never be empty just because the scan has not run yet). */
    fun mergeValues(live: Map<String, String>,
                    persisted: Map<String, String>): Map<String, String> =
        persisted + live

    fun parsePersisted(raw: String): Map<String, String> {
        // Labels renamed when a candidate was disproven (v1.10.1):
        // keep its last-known value under the new label.
        val aliases = mapOf(
            "אורות BC09 (ביט55 גבוה/63 נמוך?)" to
                "אורות BC09 גולמי (לא עוקב אור גבוה — נפסל במבחן)",
            "לוח B002 גולמי (הילוך/חגורה/אורות?)" to
                "לוח B002 גולמי (לא עוקב הילוך P/D — נפסל במבחן)")
        return raw.lines().filter { it.contains("\u0001") }
            .associate {
                val k = it.substringBefore("\u0001")
                (aliases[k] ?: k) to it.substringAfter("\u0001")
            }
    }

    private fun esc(v: String) =
        v.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n")

    private fun jsonStr(v: String?): String =
        if (v.isNullOrEmpty()) "null" else "\"${esc(v)}\""

    /** Raw hex suffix of a stored "decoded · AA BB" value, if any. */
    fun rawHexOf(value: String?): String? {
        val tail = value?.substringAfterLast(" · ", "") ?: return null
        return tail.takeIf {
            it.isNotEmpty() && it.replace(" …", "")
                .matches(Regex("[0-9A-F]{2}( [0-9A-F]{2})*"))
        }
    }

    /** Payload bytes of a stored value, from its raw hex suffix. */
    fun rawBytesOf(value: String?): List<Int> =
        rawHexOf(value)?.split(" ")?.mapNotNull { it.toIntOrNull(16) }
            ?: emptyList()

    /** Indices of bytes that differ between two payloads
     *  (v1.11.0 change highlighting + A/B compare). */
    fun changedByteIndices(a: List<Int>, b: List<Int>): List<Int> =
        (0 until maxOf(a.size, b.size)).filter { a.getOrNull(it) != b.getOrNull(it) }

    /** Bottom section of the candidate list (v1.11.6 redesign):
     *  disproven or no-response candidates, collapsed by default.
     *  Share snapshot still lists everything in full. */
    fun isBottomCandidate(c: StatusCandidate, v: String?): Boolean =
        (v != null && v.startsWith("אין תשובה")) ||
            listOf("נפסל", "אין תשובה", "NO DATA", "סגור")
                .any { c.history.contains(it) }

    /** One-line row value: decoded part only, raw hex truncated.
     *  Full value/history live behind a tap on the row. */
    fun compactValue(v: String?): String = when {
        v == null -> "ממתין…"
        v.startsWith("אין תשובה") -> "אין תשובה"
        v.contains(" · ") -> v.substringBefore(" · ")
        v.length > 20 -> v.take(17) + "…"
        else -> v
    }

    data class AbDiff(val label: String, val header: String,
                      val command: String, val changes: List<String>)

    /**
     * Guided recheck A/B compare (v1.11.0): snapshot the candidate
     * values, change ONE thing in the car (lights / gear / door /
     * seatbelt / brake / AC), snapshot again — this lists exactly
     * which bytes moved, per candidate. Candidates missing or
     * no-response in either snapshot are skipped, not diffed.
     */
    fun compareSnapshots(a: Map<String, String>,
                         b: Map<String, String>): List<AbDiff> =
        experimental.mapNotNull { c ->
            val va = a[c.label]; val vb = b[c.label]
            if (va == null || vb == null) return@mapNotNull null
            if (va.startsWith("אין תשובה") || vb.startsWith("אין תשובה"))
                return@mapNotNull null
            val ba = rawBytesOf(va); val bb = rawBytesOf(vb)
            if (ba.isEmpty() || bb.isEmpty()) return@mapNotNull null
            val idx = changedByteIndices(ba, bb)
            if (idx.isEmpty()) return@mapNotNull null
            AbDiff(c.label, c.header, c.command, idx.map { i ->
                "בייט $i: היה ${ba.getOrNull(i)?.let { "%02X".format(it) } ?: "—"}" +
                    ", עכשיו ${bb.getOrNull(i)?.let { "%02X".format(it) } ?: "—"}"
            })
        }

    /**
     * Shareable snapshot (no VIN/MAC/webhook), v1.10.1: everything
     * visible on the status tab. Candidates the scan has not reached
     * yet are explicit "pending" (never empty strings), no-response
     * is its own state, verified values are null when unknown.
     */
    fun snapshot(version: String, atIso: String, connected: Boolean,
                 demo: Boolean, values: Map<String, String>,
                 tpmsRaw: String,
                 verified: Map<String, String?> = emptyMap(),
                 candidatesAgeSec: Long = -1): String {
        val items = experimental.joinToString(",\n") { c ->
            val v = values[c.label]
            val state = when {
                v == null -> "pending"
                v.startsWith("אין תשובה") -> "no_response"
                else -> "answered"
            }
            val responds = when (state) {
                "answered" -> "true"; "no_response" -> "false"; else -> "null"
            }
            "  {\"group\": \"${esc(c.group)}\", \"label\": \"${esc(c.label)}\", " +
            "\"header\": \"${c.header}\", \"command\": \"${c.command}\", " +
            "\"history\": \"${esc(c.history)}\", " +
            "\"state\": \"$state\", \"responds\": $responds, " +
            "\"value\": ${jsonStr(v)}, \"raw_hex\": ${jsonStr(rawHexOf(v))}}"
        }
        val ver = verified.entries.joinToString(", ") {
            "\"${esc(it.key)}\": ${jsonStr(it.value)}"
        }
        val answered = experimental.count {
            values[it.label]?.startsWith("אין תשובה") == false }
        val pending = experimental.count { values[it.label] == null }
        return "{\n\"app\": \"obd-companion $version\", \"at\": \"$atIso\",\n" +
            "\"connected\": $connected, \"demo\": $demo,\n" +
            "\"scan\": {\"candidates\": ${experimental.size}, " +
            "\"answered\": $answered, \"pending\": $pending, " +
            "\"complete\": ${pending == 0}, " +
            "\"age_sec\": ${if (candidatesAgeSec >= 0) candidatesAgeSec else "null"}, " +
            "\"stale\": ${candidatesAgeSec > 60}},\n" +
            "\"tpms_7A0_22C00B_raw\": ${jsonStr(tpmsRaw)},\n" +
            "\"verified\": {$ver},\n" +
            "\"experimental\": [\n$items\n]}\n"
    }

    /** Human-readable Hebrew summary + JSON, for share/copy
     *  (Roman 2026-12-28: share this without screenshots). */
    fun snapshotText(version: String, atIso: String, connected: Boolean,
                     demo: Boolean, values: Map<String, String>,
                     tpmsRaw: String,
                     verified: Map<String, String?> = emptyMap(),
                     verifiedLines: List<String> = emptyList(),
                     rawLog: String = "",
                     candidatesAgeSec: Long = -1): String {
        val pending = experimental.count { values[it.label] == null }
        val sb = StringBuilder()
        sb.appendLine("תמונת מצב OBD — גרסה $version · $atIso")
        sb.appendLine(when {
            demo -> "מצב: הדגמה"
            connected -> "מצב: מחובר לרכב"
            else -> "מצב: לא מחובר — מוצג מצב אחרון ידוע"
        })
        if (verifiedLines.isNotEmpty()) {
            sb.appendLine("— מאומת —")
            verifiedLines.forEach { sb.appendLine(it) }
        }
        if (tpmsRaw.isNotEmpty())
            sb.appendLine("TPMS גולמי 7A0 22C00B: $tpmsRaw")
        sb.appendLine("— ניסיוני (${experimental.size} מועמדים" +
            (if (pending > 0) ", $pending ממתינים לסריקה" else ", סריקה מלאה") +
            when {
                candidatesAgeSec < 0 -> ", טרם נסרקו"
                candidatesAgeSec <= 60 -> ", עודכנו לפני $candidatesAgeSec שנ׳"
                else -> ", עודכנו לפני ${candidatesAgeSec / 60} דק׳ — לא סריקה טרייה"
            } + ") —")
        for ((g, cs) in experimental.groupBy { it.group }) {
            sb.appendLine("[$g]")
            for (c in cs) {
                val v = values[c.label]
                val mark = when {
                    v == null -> "… ממתין"
                    v.startsWith("אין תשובה") -> "✗ אין תשובה"
                    else -> "✓ $v"
                }
                sb.appendLine("$mark — ${c.label} (${c.header} ${c.command}) [${c.history}]")
            }
        }
        sb.appendLine()
        sb.appendLine("JSON:")
        sb.append(snapshot(version, atIso, connected, demo, values,
            tpmsRaw, verified, candidatesAgeSec))
        // Raw request/response log, last ~5 minutes (v1.11.0):
        // analyzable plain text instead of screenshots.
        if (rawLog.isNotBlank()) {
            sb.appendLine()
            sb.appendLine("לוג גולמי — בקשות/תשובות OBD, כ־5 דקות אחרונות:")
            sb.appendLine(rawLog)
        }
        return sb.toString()
    }

    /** Supported PID list from a 4-byte bitmap payload. */
    fun bitmapList(base: Int, p: List<Int>): String? =
        if (p.size < 4) null else (0 until 32)
            .filter { p[it / 8] and (0x80 shr (it % 8)) != 0 }
            .joinToString(" ") { "%02X".format(base + it + 1) }

    /**
     * Bitmap display for the dual-ECU functional reply (v1.11.6
     * fix): engine and TCM both answer, order varies, and taking
     * the first reply showed the TCM's short list (30 31 40) as
     * if it were the engine's. Sort by popcount: the rich bitmap
     * is the engine, the sparse one the TCM; label both.
     * Returns display text to engine payload (for raw hex suffix).
     */
    fun bitmapDisplay(base: Int,
                      payloads: List<List<Int>>): Pair<String, List<Int>>? {
        val valid = payloads.filter { it.size >= 4 }.distinct()
        if (valid.isEmpty()) return null
        val sorted = valid.sortedByDescending { p ->
            (0 until 32).count { p[it / 8] and (0x80 shr (it % 8)) != 0 } }
        val engine = sorted.first()
        val text = if (sorted.size == 1) bitmapList(base, engine) ?: return null
            else "מנוע: ${bitmapList(base, engine)} · גיר: " +
                sorted.drop(1).joinToString(" / ") { bitmapList(base, it) ?: "" }
        return text to engine.take(4)
    }

    /** Payload bit N, MSB-first from bit 0 (OBDb convention). */
    fun bit(p: List<Int>, n: Int): Int =
        if (n / 8 < p.size) (p[n / 8] shr (7 - n % 8)) and 1 else 0

    /** First bytes as binary, for raw candidate inspection. */
    fun bits(payload: List<Int>): String? =
        if (payload.isEmpty()) null
        else payload.take(4).joinToString(" ") {
            it.toString(2).padStart(8, '0')
        }
}
