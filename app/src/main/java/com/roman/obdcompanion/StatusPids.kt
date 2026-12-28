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

    const val OIL_HEADER = "7E0"; const val OIL_COMMAND = "22E001"
    const val CLIMATE_HEADER = "7B3"; const val CLIMATE_COMMAND = "220100"

    // --- experimental only (collapsed, raw) ---

    val experimental: List<StatusCandidate> = listOf(
        // Boost raw bits: not verified enough to decode/show as data.
        StatusCandidate("מנוע", "גדישה גולמית", "7E0", "22E003", "עונה גולמי, לא מפוענח") { p -> bits(p) },
        // Gear/DCT/steering gave no response on Roman's car.
        StatusCandidate("גיר", "גיר: טמפ׳ והילוך (אין תשובה ברכב)", "7E1", "2201A0", "אין תשובה ברכב (28.12)") { p ->
            if (p.size > 21) "${p[13] - 40}°C · הילוך ${p[21]}" else null
        },
        StatusCandidate("גיר", "מצמד DCT 101 (אין תשובה ברכב)", "7E1", "220101", "אין תשובה ברכב (28.12)") { p -> bits(p) },
        StatusCandidate("גיר", "מצמד DCT 102 (אין תשובה ברכב)", "7E1", "220102", "אין תשובה ברכב (28.12)") { p -> bits(p) },
        StatusCandidate("הגה", "הגה 7D1 (אין תשובה ברכב)", "7D1", "220104", "אין תשובה ברכב (28.12)") { p -> bits(p) },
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
        StatusCandidate("הגה", "הגה 7D4 (מודול חלופי)", "7D4", "220104", "אין תשובה ברכב (28.12)") { p -> bits(p) },
        StatusCandidate("בלמים", "בלמים 7D1 גולמי (מתג בלם?)", "7D1", "220101", "אין תשובה ברכב (28.12)") { p -> bits(p) },
        // Climate raw: AC compressor / blower bits hunt (same DID as
        // verified temps, first bytes raw).
        StatusCandidate("אקלים", "אקלים גולמי (מדחס מזגן?)", "7B3", "220100", "עונה גולמי, מדחס לא אומת") { p -> bits(p) },
        // Legacy Hyundai engine block 21 01 (OBDb Venue): MAP at
        // bits128-143 low-byte-first, /256 kPa. Guess on Kona.
        StatusCandidate("מנוע", "בלוק מנוע 2101 (MAP?)", "7E0", "2101", "אין תשובה ברכב (28.12)") { p ->
            if (p.size > 17) "MAP? %.0f kPa".format((p[17] * 256 + p[16]) / 256.0)
            else bits(p)
        },
        // Standard PIDs not shown elsewhere: support unknown on
        // this car (05/2F/A6/10 absent), answering itself is data.
        StatusCandidate("מנוע", "טמפ׳ יניקה תקני 010F", "7DF", "010F", "לא נבדק באמת — באג סריקה תוקן ב־1.10.1") { p ->
            if (p.isNotEmpty()) "${p[0] - 40}°C" else null
        },
        StatusCandidate("מנוע", "מצערת תקני 0111", "7DF", "0111", "לא נבדק באמת — באג סריקה תוקן ב־1.10.1") { p ->
            if (p.isNotEmpty()) "%.0f%%".format(p[0] * 100.0 / 255) else null
        },
        StatusCandidate("מנוע", "MAP תקני 010B", "7DF", "010B", "לא נבדק באמת — באג סריקה תוקן ב־1.10.1") { p ->
            if (p.isNotEmpty()) "${p[0]} kPa" else null
        },
        StatusCandidate("מנוע", "ברומטרי תקני 0133", "7DF", "0133", "לא נבדק באמת — באג סריקה תוקן ב־1.10.1") { p ->
            if (p.isNotEmpty()) "${p[0]} kPa" else null
        },
        StatusCandidate("אקלים", "טמפ׳ סביבה תקני 0146", "7DF", "0146", "לא נבדק באמת — באג סריקה תוקן ב־1.10.1") { p ->
            if (p.isNotEmpty()) "${p[0] - 40}°C" else null
        },
        StatusCandidate("מנוע", "חום שמן תקני 015C", "7DF", "015C", "לא נבדק באמת — באג סריקה תוקן ב־1.10.1") { p ->
            if (p.isNotEmpty()) "${p[0] - 40}°C" else null
        },
        // --- recheck round v1.11.0 (Roman: check ALL candidates,
        // including past ones maybe not tested well enough) ---
        // Cluster siblings of B002: B001 answered zeros, B003 a
        // constant in the 2026-12-25 scan; watch them across
        // state changes (gear/seatbelt/lights) via A/B compare.
        StatusCandidate("לוח", "לוח B001 גולמי", "7C6", "22B001",
            "ענה אפסים בסריקת 25.12, לא נבדק בשינוי מצב") { p -> bits(p) },
        StatusCandidate("לוח", "לוח B003 גולמי", "7C6", "22B003",
            "ענה קבוע בסריקת 25.12, לא נבדק בשינוי מצב") { p -> bits(p) },
        // BCM BC family neighbours of the disproven BC03/04/09:
        // if door/lock/lights live anywhere in this module, a
        // neighbouring DID is the next suspect. Raw only.
        StatusCandidate("גוף", "BC01 גולמי (משפחת BCM)", "770", "22BC01",
            "חדש — שכן של BC03/04 שנפסלו") { p -> bits(p) },
        StatusCandidate("גוף", "BC02 גולמי (משפחת BCM)", "770", "22BC02",
            "חדש — שכן של BC03/04 שנפסלו") { p -> bits(p) },
        StatusCandidate("גוף", "BC05 גולמי (משפחת BCM)", "770", "22BC05",
            "חדש — שכן של BC03/04 שנפסלו") { p -> bits(p) },
        StatusCandidate("גוף", "BC06 גולמי (משפחת BCM)", "770", "22BC06",
            "חדש — שכן של BC03/04 שנפסלו") { p -> bits(p) },
        // Standard PIDs the car itself lists as supported
        // (IDEAS-OBD-CODES.md) but the app never used.
        StatusCandidate("מנוע", "עומס מנוע תקני 0104", "7DF", "0104",
            "נתמך לפי רשימת הרכב, לא נוצל") { p ->
            if (p.isNotEmpty()) "%.0f%%".format(p[0] * 100.0 / 255) else null
        },
        StatusCandidate("מנוע", "קידום הצתה תקני 010E", "7DF", "010E",
            "נתמך לפי רשימת הרכב, לא נוצל") { p ->
            if (p.isNotEmpty()) "%.1f°".format(p[0] / 2.0 - 64) else null
        },
        StatusCandidate("מנוע", "תיקון דלק קצר 0106", "7DF", "0106",
            "נתמך לפי רשימת הרכב, לא נוצל") { p ->
            if (p.isNotEmpty()) "%.1f%%".format((p[0] - 128) * 100.0 / 128) else null
        },
        StatusCandidate("מנוע", "תיקון דלק ארוך 0107", "7DF", "0107",
            "נתמך לפי רשימת הרכב, לא נוצל") { p ->
            if (p.isNotEmpty()) "%.1f%%".format((p[0] - 128) * 100.0 / 128) else null
        },
        StatusCandidate("מנוע", "זמן מנוע תקני 011F", "7DF", "011F",
            "נתמך לפי רשימת הרכב, לא נוצל") { p ->
            if (p.size >= 2) "${p[0] * 256 + p[1]} שנ׳" else null
        },
        StatusCandidate("מנוע", "טמפ׳ קטליזטור 013C", "7DF", "013C",
            "נתמך לפי רשימת הרכב, לא נוצל") { p ->
            if (p.size >= 2) "%.0f°C".format((p[0] * 256 + p[1]) / 10.0 - 40) else null
        },
        StatusCandidate("מנוע", "עומס מוחלט 0143", "7DF", "0143",
            "נתמך לפי רשימת הרכב, לא נוצל") { p ->
            if (p.size >= 2) "%.0f%%".format((p[0] * 256 + p[1]) * 100.0 / 255) else null
        },
        StatusCandidate("מנוע", "מצב דוושה 0149", "7DF", "0149",
            "נתמך לפי רשימת הרכב, לא נוצל") { p ->
            if (p.isNotEmpty()) "%.0f%%".format(p[0] * 100.0 / 255) else null
        }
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
                 verified: Map<String, String?> = emptyMap()): String {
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
            "\"complete\": ${pending == 0}},\n" +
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
                     rawLog: String = ""): String {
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
            (if (pending > 0) ", $pending ממתינים לסריקה" else ", סריקה מלאה") + ") —")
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
            tpmsRaw, verified))
        // Raw request/response log, last ~5 minutes (v1.11.0):
        // analyzable plain text instead of screenshots.
        if (rawLog.isNotBlank()) {
            sb.appendLine()
            sb.appendLine("לוג גולמי — בקשות/תשובות OBD, כ־5 דקות אחרונות:")
            sb.appendLine(rawLog)
        }
        return sb.toString()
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
