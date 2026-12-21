package com.roman.obdcompanion

import android.content.Context
import java.io.File
import kotlin.math.abs

/** A queryable candidate: CAN header ("" = functional 7DF) + hex command. */
data class Candidate(
    val header: String = "",
    val command: String,
    val label: String = "",
    val formula: String = "",
    val unit: String = ""
) {
    val id: String get() = "${header.ifEmpty { "7DF" }}:$command"
    fun display(): String = (if (label.isNotEmpty()) "$label · " else "") +
        "${header.ifEmpty { "7DF" }} $command"
}

object PidSafety {
    private val allowedServices = setOf(0x01, 0x02, 0x03, 0x07, 0x09, 0x0A, 0x22, 0x3E)
    private val allowedAt = listOf(
        "ATE0", "ATE1", "ATL0", "ATL1", "ATS0", "ATS1", "ATH0", "ATH1",
        "ATSP0", "ATSP6", "ATSP7", "ATSP8", "ATSP9", "ATAT0", "ATAT1", "ATAT2",
        "ATRV", "ATDP", "ATDPN", "ATI", "ATST", "ATAR"
    )

    /** A CAN header is exactly 3 hex digits (11-bit) or empty = functional 7DF.
     *  Anything else (incl. pasted newlines) must never reach ATSH — a header
     *  like "7C6\r04" would smuggle a second ELM command past the whitelist. */
    fun checkHeader(raw: String): String? {
        val h = raw.uppercase().replace(" ", "").trim()
        if (h.isEmpty() || h.matches(Regex("[0-9A-F]{3}"))) return null
        return "כתובת CAN (header) חייבת להיות 3 ספרות Hex, למשל 7C6, או ריקה"
    }

    /** Returns null if allowed, else Hebrew reason. Read-only whitelist for the explorer. */
    fun check(rawCommand: String): String? {
        if (rawCommand.any { it == '\r' || it == '\n' }) return "הפקודה מכילה שורה חדשה — חסום"
        val cmd = rawCommand.uppercase().replace(" ", "").trim()
        if (cmd.isEmpty()) return "פקודה ריקה"
        if (cmd.startsWith("ATSH") || cmd.startsWith("ATCRA")) {
            val rest = cmd.removePrefix("ATSH").removePrefix("ATCRA")
            // An address is required; clearing the receive filter is ATAR.
            if (rest.matches(Regex("[0-9A-F]{3,8}"))) return null
            return "כתובת CAN לא תקינה (לביטול מסנן קבלה: ATAR)"
        }
        if (cmd.startsWith("AT")) {
            return if (allowedAt.any { cmd == it || (it == "ATST" && cmd.matches(Regex("ATST[0-9A-F]{2}"))) })
                null else "פקודת AT זו חסומה במסך החיפוש (קריאה בלבד)"
        }
        if (!cmd.matches(Regex("[0-9A-F]+")) || cmd.length % 2 != 0)
            return "הפקודה חייבת להיות Hex באורך זוגי, למשל 012F או 22B002"
        val service = cmd.substring(0, 2).toInt(16)
        val minLen = when (service) { 0x22 -> 6; 0x01, 0x02, 0x09, 0x3E -> 4; else -> 2 }
        if (cmd.length < minLen)
            return "הפקודה קצרה מדי לשירות %02X (צריך לפחות %d ספרות Hex)".format(service, minLen)
        if (service !in allowedServices)
            return "שירות %02X חסום — מסך החיפוש הוא קריאה בלבד (מותר: 01, 02, 03, 07, 09, 0A, 22, 3E)".format(service)
        return null
    }
}

object PidUtil {
    fun hex(bytes: List<Int>): String = bytes.joinToString(" ") { "%02X".format(it) }
    fun hexCompact(bytes: List<Int>): String = bytes.joinToString("") { "%02X".format(it) }

    /** Payload bytes after the positive-response echo, or null. */
    fun payload(command: String, resp: String): List<Int>? {
        val cmd = command.uppercase().replace(" ", "")
        if (cmd.startsWith("AT") || cmd.length < 2) return null
        val bytes = Elm.hexBytes(resp)
        if (bytes.isEmpty()) return null
        val service = cmd.substring(0, 2).toIntOrNull(16) ?: return null
        return when (service) {
            0x01, 0x02, 0x09 -> {
                if (cmd.length < 4) return null
                val pid = cmd.substring(2, 4).toIntOrNull(16) ?: return null
                val expect = 0x40 + service
                for (i in 0 until bytes.size - 1)
                    if (bytes[i] == expect && bytes[i + 1] == pid)
                        return bytes.subList(i + 2, bytes.size)
                null
            }
            0x22 -> {
                if (cmd.length < 6) return null
                val hi = cmd.substring(2, 4).toInt(16); val lo = cmd.substring(4, 6).toInt(16)
                for (i in 0 until bytes.size - 2)
                    if (bytes[i] == 0x62 && bytes[i + 1] == hi && bytes[i + 2] == lo)
                        return bytes.subList(i + 3, bytes.size)
                null
            }
            0x3E -> if (bytes.contains(0x7E)) emptyList() else null
            else -> { // 03/07/0A etc.
                val expect = 0x40 + service
                val idx = bytes.indexOf(expect)
                if (idx >= 0) bytes.subList(idx + 1, bytes.size) else null
            }
        }
    }

    /** Classify a response: POSITIVE / NRC-xx / NO_DATA / ERROR / EMPTY + Hebrew label. */
    fun classify(command: String, resp: String): Pair<String, String> {
        val up = resp.uppercase()
        val bytes = Elm.hexBytes(resp)
        // negative response 7F <service> <nrc> — service must match the request,
        // a bare 0x7F inside a positive payload is data, not an NRC.
        val reqService = command.uppercase().replace(" ", "").take(2).toIntOrNull(16)
        for (i in 0 until bytes.size - 2) {
            if (bytes[i] == 0x7F && bytes[i + 1] == reqService) {
                val nrc = bytes[i + 2]
                val label = when (nrc) {
                    0x31 -> "לא קיים / מחוץ לטווח (31)"
                    0x33 -> "קיים אבל דורש גישת אבטחה (33)"
                    0x22 -> "קיים אבל התנאים לא מתאימים כרגע (22)"
                    0x78 -> "המודול עדיין מעבד — נסה שוב (78)"
                    0x7F -> "לא נתמך במצב הנוכחי (7F)"
                    0x11 -> "השירות לא נתמך במודול (11)"
                    0x12 -> "תת-פונקציה לא נתמכת (12)"
                    0x13 -> "אורך הודעה שגוי (13)"
                    else -> "תשובה שלילית NRC %02X".format(nrc)
                }
                return "NRC%02X".format(nrc) to label
            }
        }
        if (payload(command, resp) != null) return "POSITIVE" to "ענה ✓"
        return when {
            up.contains("NO DATA") -> "NO_DATA" to "אין נתונים (NO DATA)"
            up.contains("CAN ERROR") || up.contains("UNABLE") || up.contains("BUS") ->
                "ERROR" to "שגיאת תקשורת"
            up.contains("STOPPED") -> "ERROR" to "הופסק"
            resp.isBlank() || up.replace(">", "").isBlank() -> "EMPTY" to "אין תשובה (timeout)"
            else -> "OTHER" to "תשובה לא מזוהה"
        }
    }

    val pidNames: Map<Int, String> = mapOf(
        0x01 to "מצב נורת מנוע ומוניטורים", 0x02 to "DTC של freeze frame",
        0x03 to "מצב מערכת דלק", 0x04 to "עומס מנוע מחושב", 0x05 to "טמפרטורת נוזל קירור",
        0x06 to "תיקון דלק קצר טווח B1", 0x07 to "תיקון דלק ארוך טווח B1",
        0x08 to "תיקון דלק קצר טווח B2", 0x09 to "תיקון דלק ארוך טווח B2",
        0x0A to "לחץ דלק", 0x0B to "לחץ סעפת יניקה (MAP)", 0x0C to "סל״ד מנוע",
        0x0D to "מהירות רכב", 0x0E to "קידום הצתה", 0x0F to "טמפרטורת אוויר יניקה",
        0x10 to "זרימת אוויר MAF", 0x11 to "מצב מצערת", 0x12 to "אוויר משני",
        0x13 to "חיישני חמצן", 0x14 to "חיישן חמצן B1S1", 0x15 to "חיישן חמצן B1S2",
        0x1C to "תקן OBD", 0x1F to "זמן מהתנעה", 0x21 to "מרחק עם נורת מנוע דולקת",
        0x22 to "לחץ דלק יחסי לוואקום", 0x23 to "לחץ מסילת דלק",
        0x2C to "EGR מבוקש", 0x2D to "שגיאת EGR", 0x2E to "אידוי מבוקש",
        0x2F to "מפלס דלק במיכל", 0x30 to "חימומים מאז מחיקת קודים",
        0x31 to "מרחק מאז מחיקת קודים", 0x33 to "לחץ ברומטרי",
        0x3C to "טמפרטורת ממיר קטליטי", 0x42 to "מתח מודול בקרה",
        0x43 to "עומס מוחלט", 0x44 to "יחס אוויר/דלק מבוקש", 0x45 to "מצב מצערת יחסי",
        0x46 to "טמפרטורת אוויר חיצונית", 0x47 to "מצערת מוחלטת B",
        0x49 to "דוושת גז D", 0x4A to "דוושת גז E", 0x4C to "מצערת מבוקשת",
        0x4D to "זמן עם נורת מנוע", 0x4E to "זמן מאז מחיקת קודים",
        0x51 to "סוג דלק", 0x52 to "אחוז אתנול", 0x5A to "דוושת גז יחסית",
        0x5C to "טמפרטורת שמן מנוע", 0x5E to "קצב זרימת דלק",
        0x61 to "מומנט מבוקש", 0x62 to "מומנט בפועל", 0x63 to "מומנט ייחוס",
        0x67 to "טמפרטורת נוזל קירור (חיישנים)", 0x68 to "טמפרטורת אוויר יניקה (חיישנים)",
        0xA6 to "קילומטראז׳ כולל (אודומטר)"
    )

    /** Well-known candidates to try on the Kona. Unverified ones are labeled as such. */
    val presets: List<Candidate> = listOf(
        Candidate("", "012F", "מפלס דלק תקני", "A*100/255", "%"),
        Candidate("", "01A6", "קילומטראז׳ תקני", "(A*16777216+B*65536+C*256+D)/10", "ק״מ"),
        Candidate("", "015E", "קצב דלק תקני", "(A*256+B)/20", "ל׳/שעה"),
        Candidate("", "0110", "MAF תקני", "(A*256+B)/100", "גר׳/שנ׳"),
        Candidate("7C6", "22B002", "לוח שעונים יונדאי/קיה — דלק+קילומטראז׳ (קהילה)", "E*0.5", "ל׳"),
        Candidate("7E0", "22E001", "מנוע יונדאי — חום שמן/יניקה (מועמד — לא מאומת)", "B*0.75-48", "°C"),
        Candidate("7A0", "22C00B", "TPMS יונדאי/קיה — לחצי צמיגים (מועמד — לא מאומת)"),
        Candidate("770", "22B00A", "גוף/דלתות — מועמד לחיפוש דלת (לא מאומת)"),
        Candidate("7C6", "22B00A", "לוח שעונים — מועמד לדלת/אזהרות (לא מאומת)"),
        Candidate("7E0", "22F190", "VIN מהמנוע"),
        Candidate("", "0902", "VIN תקני")
    )

    val modulePresets: List<Pair<String, String>> = listOf(
        "7E0" to "מנוע (ECM)", "7E1" to "גיר (TCM)", "7E2" to "בקרת רכב/היברידי",
        "7E4" to "סוללה/טעינה", "7C6" to "לוח שעונים (Cluster)",
        "7A0" to "TPMS / גוף", "770" to "גוף (BCM?)", "794" to "מודול נוסף",
        "7B3" to "מיזוג (HVAC?)", "7D6" to "TPMS ישן/גוף", "7DF" to "שידור פונקציונלי (כל המודולים)"
    )
}

/** Tiny formula evaluator over payload bytes A..Z. Supports + - * / % & | ^ << >> ( ) unary -. */
object Formula {
    fun eval(formula: String, bytes: List<Int>): Double? {
        if (formula.isBlank() || formula.length > 200) return null
        return try {
            val p = Parser(formula.uppercase(), bytes)
            val v = p.parseOr()
            // Missing byte / division by zero must read as "no data", never
            // as a plausible-looking 0 or NaN on the dashboard.
            if (!p.atEnd() || v.isNaN() || v.isInfinite()) null else v
        } catch (e: Exception) { null }
    }

    private class Parser(private val s: String, private val bytes: List<Int>) {
        private var i = 0
        private var depth = 0
        private fun enter() { if (++depth > 40) throw IllegalArgumentException("too deep") }
        private fun exit() { depth-- }
        fun atEnd(): Boolean { skip(); return i >= s.length }
        private fun skip() { while (i < s.length && s[i] == ' ') i++ }
        private fun peek(): Char { skip(); return if (i < s.length) s[i] else '\u0000' }
        private fun eat(c: Char): Boolean { if (peek() == c) { i++; return true }; return false }

        fun parseOr(): Double { var v = parseAnd(); while (eat('|')) v = (v.toLong() or parseAnd().toLong()).toDouble(); return v }
        private fun parseAnd(): Double { var v = parseShift(); while (true) {
            if (peek() == '&') { i++; v = (v.toLong() and parseShift().toLong()).toDouble() }
            else if (peek() == '^') { i++; v = (v.toLong() xor parseShift().toLong()).toDouble() }
            else return v
        } }
        private fun parseShift(): Double { var v = parseAdd(); while (true) {
            skip()
            if (s.startsWith("<<", i)) { i += 2; v = (v.toLong() shl parseAdd().toInt()).toDouble() }
            else if (s.startsWith(">>", i)) { i += 2; v = (v.toLong() shr parseAdd().toInt()).toDouble() }
            else return v
        } }
        private fun parseAdd(): Double { var v = parseMul(); while (true) {
            if (eat('+')) v += parseMul() else if (eat('-')) v -= parseMul() else return v
        } }
        private fun parseMul(): Double { var v = parseUnary(); while (true) {
            if (eat('*')) v *= parseUnary()
            else if (eat('/')) { val d = parseUnary(); v = if (d == 0.0) Double.NaN else v / d }
            else if (eat('%')) { val d = parseUnary(); v = if (d == 0.0) Double.NaN else v % d }
            else return v
        } }
        private fun parseUnary(): Double {
            enter()
            try {
                if (eat('-')) return -parseUnary()
                if (eat('+')) return parseUnary()
                if (eat('~')) return parseUnary().toLong().inv().toDouble()
                return parseAtom()
            } finally { exit() }
        }
        private fun parseAtom(): Double {
            val c = peek()
            if (c == '(') { i++; enter(); val v = try { parseOr() } finally { exit() }; if (!eat(')')) throw IllegalArgumentException(")"); return v }
            if (c in 'A'..'Z') { i++; val idx = c - 'A'; if (idx >= bytes.size) throw IllegalArgumentException("missing byte $c"); return bytes[idx].toDouble() }
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
            if (start == i) throw IllegalArgumentException("bad token")
            return s.substring(start, i).toDouble()
        }
    }
}

/** Session log file for explorer TX/RX, rotated at ~5MB. */
object ExplorerLog {
    @Volatile var enabled = true
    private var file: File? = null
    fun init(ctx: Context) {
        file = File(File(ctx.filesDir, "logs").apply { mkdirs() }, "explorer.log")
        enabled = ctx.getSharedPreferences("explorer", Context.MODE_PRIVATE).getBoolean("logEnabled", true)
    }
    fun setEnabled(ctx: Context, on: Boolean) {
        enabled = on
        ctx.getSharedPreferences("explorer", Context.MODE_PRIVATE).edit().putBoolean("logEnabled", on).apply()
    }
    @Synchronized fun log(line: String) {
        val line = AppLog.sanitize(line)
        if (!enabled) return
        val f = file ?: return
        try {
            if (f.exists() && f.length() > 5_000_000) {
                val old = File(f.parentFile, "explorer.log.1")
                if (old.exists()) old.delete()
                f.renameTo(old)
            }
            f.appendText("${System.currentTimeMillis()} $line\n")
        } catch (_: Exception) {}
    }
    fun file(): File? = file
    fun sizeKb(): Long = (file?.length() ?: 0) / 1024
    @Synchronized fun clear() { try { file?.delete() } catch (_: Exception) {} }
    fun tail(chars: Int = 6000): String = try {
        val f = file ?: return ""
        if (!f.exists()) "" else {
            // Read only the tail bytes; the log can be several MB and this
            // is called from the UI thread.
            val want = minOf(f.length(), chars * 2L + 1024)
            java.io.RandomAccessFile(f, "r").use { raf ->
                raf.seek(f.length() - want)
                val buf = ByteArray(want.toInt()); raf.readFully(buf)
                String(buf, Charsets.UTF_8).takeLast(chars)
            }
        }
    } catch (_: Exception) { "" }
}

// ---------- differential experiment analysis ----------
data class ExpSample(val tMs: Long, val candidateId: String, val bytes: List<Int>)
data class ExpEvent(val tMs: Long, val label: String)
data class RankedByte(
    val candidateId: String, val byteIndex: Int, val bit: Int, // bit -1 = whole byte
    val score: Double, val before: String, val after: String, val note: String
)

object ExperimentAnalysis {
    /**
     * Rank bytes/bits by how cleanly they track event markers:
     * stable within segments, changing across event boundaries, returning after reverse events.
     */
    fun rank(samples: List<ExpSample>, events: List<ExpEvent>): List<RankedByte> {
        if (events.isEmpty() || samples.isEmpty()) return emptyList()
        val bounds = listOf(Long.MIN_VALUE) + events.map { it.tMs } + listOf(Long.MAX_VALUE)
        val byCandidate = samples.groupBy { it.candidateId }
        val out = mutableListOf<RankedByte>()
        for ((cid, list) in byCandidate) {
            val sorted = list.sortedBy { it.tMs }
            val maxLen = sorted.maxOfOrNull { it.bytes.size } ?: 0
            for (bi in 0 until maxLen) {
                for (bit in -1..7) {
                    fun value(s: ExpSample): Int? {
                        if (bi >= s.bytes.size) return null
                        return if (bit < 0) s.bytes[bi] else (s.bytes[bi] shr bit) and 1
                    }
                    // segment modes + stability
                    val segMode = mutableListOf<Int?>()
                    var stabilitySum = 0.0; var segCount = 0
                    for (seg in 0 until bounds.size - 1) {
                        val vals = sorted.filter { it.tMs >= bounds[seg] && it.tMs < bounds[seg + 1] }
                            .mapNotNull { value(it) }
                        if (vals.isEmpty()) { segMode += null; continue }
                        val mode = vals.groupingBy { it }.eachCount().maxByOrNull { it.value }!!
                        segMode += mode.key
                        stabilitySum += mode.value.toDouble() / vals.size
                        segCount++
                    }
                    if (segCount < 2) continue
                    val stability = stabilitySum / segCount
                    if (stability < 0.6) continue // noisy / counter
                    var changes = 0; var boundaries = 0
                    for (seg in 1 until segMode.size) {
                        val a = segMode[seg - 1]; val b = segMode[seg]
                        if (a != null && b != null) { boundaries++; if (a != b) changes++ }
                    }
                    if (boundaries == 0 || changes == 0) continue
                    val changeRatio = changes.toDouble() / boundaries
                    // bonus: value returns to an earlier state (toggle behavior, e.g. door)
                    val distinct = segMode.filterNotNull().distinct().size
                    val toggleBonus = if (distinct == 2 && segCount >= 3) 0.25 else 0.0
                    val score = stability * 0.5 + changeRatio * 0.5 + toggleBonus
                    val seq = segMode.joinToString(" → ") { it?.toString() ?: "?" }
                    out += RankedByte(
                        cid, bi, bit, score,
                        before = segMode.firstOrNull { it != null }?.toString() ?: "?",
                        after = seq,
                        note = "יציבות ${"%.0f".format(stability * 100)}% · השתנה ב־$changes/$boundaries אירועים"
                    )
                }
            }
        }
        return out.sortedByDescending { it.score }.take(30)
    }
}

/** Simulated ELM327 for demo mode, incl. a fake door DID the wizard can toggle. */
object DemoElm {
    @Volatile var doorOpen = false
    @Volatile var fuelPct = 62.0
    private var header = "7DF"
    private var receiveFilter: String? = null
    private var tick = 0

    /** Test/demo helper: forget header + receive filter state. */
    fun reset() { header = "7DF"; receiveFilter = null; tick = 0; fuelPct = 62.0; doorOpen = false }

    fun cmd(command: String, @Suppress("UNUSED_PARAMETER") timeoutMs: Long = 4000): String {
        val c = command.uppercase().replace(" ", "")
        tick++
        // Simulate the ELM327 receive filter: with ATCRAxxx set, replies
        // from other CAN ids are blocked (NO DATA) until ATAR clears it.
        // This is the v1.1 frozen-values bug, reproducible in demo/tests.
        val filter = receiveFilter
        val blocked = filter != null && !c.startsWith("AT") && run {
            val respId = if (header == "7DF") null else header.toIntOrNull(16)?.plus(8)
            if (respId == null) filter.toIntOrNull(16) !in 0x7E8..0x7EF
            else filter != "%03X".format(respId)
        }
        val resp = when {
            blocked -> "NO DATA"
            c.startsWith("ATSH") -> { header = c.removePrefix("ATSH"); "OK" }
            c == "ATAR" -> { receiveFilter = null; "OK" }
            c.startsWith("ATCRA") -> {
                val rest = c.removePrefix("ATCRA")
                if (rest.isEmpty()) "?" else { receiveFilter = rest; "OK" }
            }
            c.startsWith("AT") -> if (c == "ATRV") "14.1V" else "OK"
            c == "0100" -> "4100BE3FA813" // includes 2F? bitmap: bits for 01..20
            c == "0120" -> "4120A0028001"
            c == "0140" -> "414040000002"
            c == "0160" -> "416000000001"
            c == "0180" -> "418000000001"
            c == "01A0" -> "41A004000000"
            c == "010C" -> "410C" + "%04X".format((850 + (tick % 20) * 40) * 4)
            c == "010D" -> "410D00"
            c == "0105" -> "410582"
            c == "012F" -> "412F" + "%02X".format((fuelPct * 255 / 100).toInt())
            c == "015E" -> "415E0014"
            c == "0110" -> "411001F4"
            c == "0142" -> "41423718"
            c == "0131" -> "41310FA0"
            c == "0101" -> "410100000000"
            c == "01A6" -> "41A6" + "%08X".format(845120)
            c == "03" -> "43010420"
            c == "07" || c == "0A" -> "4" + c[1] + "0000"
            c == "0902" -> "490201" + "KM8K3CA5XNU000001".map { "%02X".format(it.code) }.joinToString("")
            c == "3E00" -> if (header in setOf("7E0", "7E1", "7C6", "7A0", "770", "7DF")) "7E00" else "NO DATA"
            c == "22B002" && header == "7C6" -> {
                // payload: idx4 fuel volume/0.5, idx6-8 odometer, idx10 door bit (demo)
                val fuelByte = (fuelPct / 100 * 47 / 0.5).toInt()
                val p = mutableListOf(0x00, 0x00, 0x00, 0x00, fuelByte, 0x00, 0x01, 0x4A, 0x20, 0x00,
                    if (doorOpen) 0x01 else 0x00, 0x00)
                // Emit real ELM327 ISO-TP multi-frame formatting, like the
                // car does, so demo exercises the reassembly parser.
                val all = listOf(0x62, 0xB0, 0x02) + p
                val frames = all.chunked(7).mapIndexed { i, chunk ->
                    val padded = chunk + List(7 - chunk.size) { 0xAA }
                    "$i:" + PidUtil.hexCompact(padded)
                }
                "%03X ".format(all.size) + frames.joinToString(" ")
            }
            c == "22B00A" && (header == "770" || header == "7C6") ->
                "62B00A" + if (doorOpen) "010000" else "000000"
            c == "22C00B" && header == "7A0" -> "62C00B" + "9A9B9C9D" // tyre pressures demo
            c == "22E001" && header == "7E0" -> "62E001" + "00".repeat(35) + "78"
            c == "22F190" -> "62F190" + "KM8K3CA5XNU000001".map { "%02X".format(it.code) }.joinToString("")
            c.startsWith("22") -> "7F2231"
            c.startsWith("01") -> "NO DATA"
            else -> "NO DATA"
        }
        // Explorer raw TX/RX lives in explorer.log (v1.6.4): the
        // summary app log must not flood during a wizard sampling run.
        ExplorerLog.log("TX $header $command | RX $resp")
        return resp + "\r>"
    }
}
