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
    // 0x21 = legacy Hyundai/Kia read block (e.g. ATF temp 21A0).
    private val allowedServices = setOf(0x01, 0x02, 0x03, 0x07, 0x09, 0x0A, 0x21, 0x22, 0x3E)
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
            // 0x21 legacy blocks echo the PID too (61 A0 ...): payload
            // starts after it, same Torque-letter convention as 01.
            0x01, 0x02, 0x09, 0x21 -> {
                if (cmd.length < 4) return null
                val pid = cmd.substring(2, 4).toIntOrNull(16) ?: return null
                val expect = 0x40 + service
                for (i in 0 until bytes.size - 1)
                    if (bytes[i] == expect && bytes[i + 1] == pid) {
                        // Functional requests are answered by engine
                        // AND TCM (bitmaps 0120/0140, 2026-12-29);
                        // stop at the second ECU's echo so its bytes
                        // don't append to the first payload.
                        var end = bytes.size
                        for (j in i + 3 until bytes.size - 1)
                            if (bytes[j] == expect && bytes[j + 1] == pid) { end = j; break }
                        return bytes.subList(i + 2, end)
                    }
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

// ---------- guided experiment: behaviour, state machine, analysis (v1.8) ----------
/** What kind of thing the user is hunting. Templates are by behaviour,
 *  not by car part: a door, a lock and a lamp are all TOGGLE. */
enum class BehaviorType(val labelHe: String, val hintHe: String) {
    TOGGLE("אירוע דו־מצבי", "דלת, נעילה, אור, בלם יד — מצב א׳ ומצב ב׳"),
    MOMENTARY("לחצן רגעי", "צפצוף, הבהוב, לחיצת כפתור — אירוע קצר וחוזר"),
    CHANGING("ערך משתנה", "טמפרטורה, לחץ, מפלס — ערך ידוע בשתי נקודות"),
    CONDITIONS("השוואת תנאים", "מנוע קר מול חם, סוויץ׳ כבוי מול דלוק")
}

data class ExpSample(val tMs: Long, val candidateId: String, val bytes: List<Int>)
data class ExpEvent(val tMs: Long, val label: String)
/** One labelled stretch of recording. state "A"/"B" is evidence;
 *  state "X" is the transition itself and is excluded from analysis. */
data class ExpSegment(val state: String, val startMs: Long, val endMs: Long)

data class RankedSignal(
    val candidateId: String, val byteIndex: Int, val bit: Int, // bit -1 = whole byte
    val score: Double, // 0..1, explained in evidence
    val valueA: Int, val valueB: Int,
    val cyclesOk: Int, val cyclesTotal: Int,
    val samplesUsed: Int, val evidence: String,
    /** Value changes INSIDE labelled segments, where nothing was
     *  supposed to move. A real state bit: ~0. A counter decoy: many. */
    val withinFlips: Int = 0
) {
    val whatHe: String get() = if (bit < 0) "בייט ${'A' + byteIndex}"
        else "בייט ${'A' + byteIndex} ביט $bit"
    fun formula(): String {
        val letter = 'A' + byteIndex
        return if (bit < 0) "$letter" else "($letter>>$bit)&1"
    }
}

enum class ExpPhase { SETUP, BASELINE_A, READY_TO_B, TRANSITION_TO_B, SAMPLE_B,
    READY_TO_A, TRANSITION_TO_A, DONE }

/**
 * Pure state machine for one guided experiment (v1.8). One phase at a
 * time, one primary action per phase. reset() is the single explicit
 * "new experiment": samples, segments, events AND the ranked result
 * are cleared together — the v1.7 bug was lastRanked surviving into
 * the next experiment and being saved as its result.
 */
class GuidedExperiment {
    var phase: ExpPhase = ExpPhase.SETUP; private set
    var cycles: Int = 0; private set
    val samples = mutableListOf<ExpSample>()
    val segments = mutableListOf<ExpSegment>()
    val events = mutableListOf<ExpEvent>()
    var ranked: List<RankedSignal> = emptyList()
    private var segmentStartMs: Long = 0
    private var currentState: String = "A"

    fun reset() {
        phase = ExpPhase.SETUP; cycles = 0
        synchronized(samples) { samples.clear() }
        synchronized(segments) { segments.clear() }
        synchronized(events) { events.clear() }
        ranked = emptyList(); segmentStartMs = 0; currentState = "A"
    }
    fun startBaseline(nowMs: Long): Boolean {
        if (phase != ExpPhase.SETUP && phase != ExpPhase.DONE) return false
        // Starting again from DONE is a new experiment: clear everything.
        if (phase == ExpPhase.DONE) reset()
        phase = ExpPhase.BASELINE_A; currentState = "A"; segmentStartMs = nowMs
        events += ExpEvent(nowMs, "בסיס A")
        return true
    }
    /** Baseline/sample stretch has enough samples: wait for the user. */
    fun stretchReady(): Boolean {
        phase = when (phase) {
            ExpPhase.BASELINE_A -> ExpPhase.READY_TO_B
            ExpPhase.SAMPLE_B -> ExpPhase.READY_TO_A
            else -> return false
        }
        return true
    }
    /** User pressed "moving to B now" BEFORE acting: close the A
     *  segment, open an excluded transition. */
    fun beginTransition(nowMs: Long): Boolean {
        val toB = phase == ExpPhase.READY_TO_B
        if (!toB && phase != ExpPhase.READY_TO_A) return false
        closeSegment(nowMs)
        segmentStartMs = nowMs
        phase = if (toB) ExpPhase.TRANSITION_TO_B else ExpPhase.TRANSITION_TO_A
        events += ExpEvent(nowMs, if (toB) "מעבר ל־B" else "חזרה ל־A")
        return true
    }
    /** User finished acting and things settled: close the excluded
     *  transition, start sampling the new state. */
    fun endTransition(nowMs: Long): Boolean {
        val toB = phase == ExpPhase.TRANSITION_TO_B
        if (!toB && phase != ExpPhase.TRANSITION_TO_A) return false
        synchronized(segments) { segments += ExpSegment("X", segmentStartMs, nowMs) }
        currentState = if (toB) "B" else "A"
        segmentStartMs = nowMs
        if (!toB) cycles++ // A->B->A completed
        phase = if (toB) ExpPhase.SAMPLE_B else ExpPhase.BASELINE_A
        events += ExpEvent(nowMs, "דגימת $currentState")
        return true
    }
    /** Finish from a ready phase (after at least one full cycle for
     *  toggle-like behaviours; the analysis enforces evidence). */
    fun finish(nowMs: Long): Boolean {
        if (phase != ExpPhase.READY_TO_B && phase != ExpPhase.READY_TO_A &&
            phase != ExpPhase.BASELINE_A && phase != ExpPhase.SAMPLE_B) return false
        closeSegment(nowMs)
        phase = ExpPhase.DONE
        events += ExpEvent(nowMs, "סיום")
        return true
    }
    fun cancel() = reset()
    private fun closeSegment(nowMs: Long) {
        if (segmentStartMs > 0 && nowMs > segmentStartMs)
            synchronized(segments) { segments += ExpSegment(currentState, segmentStartMs, nowMs) }
    }
    fun addSample(s: ExpSample) {
        synchronized(samples) { if (samples.size < 30000) samples += s }
    }
    fun samplesSnapshot(): List<ExpSample> = synchronized(samples) { samples.toList() }
    fun segmentsSnapshot(): List<ExpSegment> = synchronized(segments) { segments.toList() }
}

object ExperimentAnalysis {
    const val MIN_SAMPLES_PER_SEGMENT = 3

    /**
     * Rank signals by labelled A/B segments (v1.8). Transitions are
     * excluded, a full A->B->A cycle is required, segments with too
     * few samples are ignored, and a byte and its bits are grouped
     * into ONE signal (the simplest representation that explains the
     * evidence). Score is 0..1: stability 40% + change with the
     * action 40% + return on the reverse action 20%.
     */
    fun analyze(samples: List<ExpSample>, segments: List<ExpSegment>,
                nameA: String = "A", nameB: String = "B"): List<RankedSignal> {
        val segs = segments.filter { it.state == "A" || it.state == "B" }
        // Need at least A,B,A in order.
        val states = segs.map { it.state }
        var cyclesTotal = 0
        for (i in 0 until states.size - 2)
            if (states[i] == "A" && states[i + 1] == "B" && states[i + 2] == "A") cyclesTotal++
        if (cyclesTotal == 0 || samples.isEmpty()) return emptyList()

        val out = mutableListOf<RankedSignal>()
        for ((cid, list) in samples.groupBy { it.candidateId }) {
            val sorted = list.sortedBy { it.tMs }
            val maxLen = sorted.maxOfOrNull { it.bytes.size } ?: 0
            for (bi in 0 until maxLen) {
                // Evaluate whole byte and each bit, keep one winner per byte.
                var best: RankedSignal? = null
                for (bit in -1..7) {
                    val r = evaluate(cid, sorted, segs, bi, bit, cyclesTotal, nameA, nameB)
                        ?: continue
                    val cur = best
                    // Prefer the simpler bit when it explains almost as well.
                    if (cur == null || r.score > cur.score + 0.02 ||
                        (r.bit >= 0 && cur.bit < 0 && r.score >= cur.score - 0.02)) best = r
                }
                best?.let { out += it }
            }
        }
        return out.sortedByDescending { it.score }.take(12)
    }

    private fun evaluate(cid: String, sorted: List<ExpSample>, segs: List<ExpSegment>,
                         bi: Int, bit: Int, cyclesTotal: Int,
                         nameA: String, nameB: String): RankedSignal? {
        fun value(s: ExpSample): Int? {
            if (bi >= s.bytes.size) return null
            return if (bit < 0) s.bytes[bi] else (s.bytes[bi] shr bit) and 1
        }
        data class Seg(val state: String, val mode: Int, val stability: Double,
                       val n: Int, val flips: Int)
        val usable = mutableListOf<Seg>()
        var samplesUsed = 0
        for (seg in segs) {
            val vals = sorted.filter { it.tMs >= seg.startMs && it.tMs < seg.endMs }
                .mapNotNull { value(it) }
            if (vals.size < MIN_SAMPLES_PER_SEGMENT) continue
            val mode = vals.groupingBy { it }.eachCount().maxByOrNull { it.value }!!
            val flips = (1 until vals.size).count { vals[it] != vals[it - 1] }
            usable += Seg(seg.state, mode.key, mode.value.toDouble() / vals.size,
                vals.size, flips)
            samplesUsed += vals.size
        }
        // Still need a usable A,B,A after dropping thin segments.
        var usableCycles = 0
        for (i in 0 until usable.size - 2)
            if (usable[i].state == "A" && usable[i + 1].state == "B" &&
                usable[i + 2].state == "A") usableCycles++
        if (usableCycles == 0) return null
        val stability = usable.map { it.stability }.average()
        if (stability < 0.7) return null // noisy / counter / drift
        // v1.9 decoy gate (2026-12-27 car lesson): engine counter bits
        // scored 0.88-0.92 with 10/10 transitions yet failed live,
        // because they keep moving while nothing is touched. A real
        // state bit is still inside a segment; a counter is not.
        // Every segment must be mostly one value (>=85%: the real
        // false positive sat at 81% with one contiguous excursion per
        // segment), and flips stay glitch-scale (an isolated glitch
        // is 2 flips; a counter flips far more).
        if (usable.any { it.stability < 0.85 }) return null
        val withinFlips = usable.sumOf { it.flips }
        if (withinFlips > usable.size * 2) return null
        val aModes = usable.filter { it.state == "A" }.map { it.mode }
        val bModes = usable.filter { it.state == "B" }.map { it.mode }
        if (aModes.isEmpty() || bModes.isEmpty()) return null
        val valueA = aModes.groupingBy { it }.eachCount().maxByOrNull { it.value }!!.key
        val valueB = bModes.groupingBy { it }.eachCount().maxByOrNull { it.value }!!.key
        if (valueA == valueB) return null
        // Change: adjacent A<->B pairs whose modes differ as expected.
        var pairs = 0; var changed = 0
        for (i in 1 until usable.size) {
            if (usable[i].state == usable[i - 1].state) continue
            pairs++
            val expectFrom = if (usable[i - 1].state == "A") valueA else valueB
            val expectTo = if (usable[i].state == "A") valueA else valueB
            if (usable[i - 1].mode == expectFrom && usable[i].mode == expectTo) changed++
        }
        if (pairs == 0 || changed == 0) return null
        // Return: completed cycles where A after B is back at valueA.
        var cyclesOk = 0
        for (i in 0 until usable.size - 2)
            if (usable[i].state == "A" && usable[i + 1].state == "B" &&
                usable[i + 2].state == "A" && usable[i].mode == valueA &&
                usable[i + 1].mode == valueB && usable[i + 2].mode == valueA) cyclesOk++
        val changeRatio = changed.toDouble() / pairs
        val returnRatio = if (usableCycles > 0) cyclesOk.toDouble() / usableCycles else 0.0
        val score = (stability * 0.4 + changeRatio * 0.4 + returnRatio * 0.2)
            .coerceIn(0.0, 1.0)
        val evidence = "ב־$nameA הערך $valueA, ב־$nameB הערך $valueB · " +
            "השתנה נכון ב־$changed/$pairs מעברים · חזר ל־$valueA ב־$cyclesOk/$usableCycles מחזורים · " +
            "יציבות ${"%.0f".format(stability * 100)}% · תנועות בתוך מצב: $withinFlips · $samplesUsed דגימות"
        return RankedSignal(cid, bi, bit, score, valueA, valueB,
            cyclesOk, usableCycles, samplesUsed, evidence, withinFlips)
    }

    /** One-sentence verdict for the result screen. */
    fun verdict(ranked: List<RankedSignal>): String = when {
        ranked.isEmpty() ->
            "לא נמצא אות שעוקב אחרי הפעולה. נסה עוד מחזור, מועמדים אחרים, או מודול אחר."
        ranked.first().score >= 0.85 && ranked.first().cyclesOk == ranked.first().cyclesTotal ->
            "נמצא מועמד חזק — הוא השתנה עם הפעולה וחזר בכל מחזור."
        ranked.first().score >= 0.65 ->
            "נמצא מועמד סביר, אבל הראיות לא מלאות. אמת אותו חי לפני שמירה."
        else -> "המועמדים חלשים. עוד מחזור אחד או שניים יכריעו."
    }
}


/**
 * v1.9: candidate packs by question, not one bag for everything.
 * The 2026-12-27 door hunt sampled engine/VIN candidates for a body
 * question; engine counters then impersonated the lock. A focused
 * pack keeps irrelevant modules out and sampling fast. Matching is
 * by simple Hebrew/English keywords in the search name; unknown
 * questions get the small standard pack, never the whole bag.
 */
object CandidatePacks {
    private fun byId(vararg ids: String): List<Candidate> =
        PidUtil.presets.filter { it.id in ids }
    val body = byId("770:22B00A", "7C6:22B00A", "7C6:22B002", "7A0:22C00B")
    val engine = byId("7E0:22E001", "7DF:015E", "7DF:0110")
    val tyres = byId("7A0:22C00B", "7C6:22B002")
    val fuel = byId("7C6:22B002", "7DF:012F", "7DF:015E", "7DF:01A6")
    val standard = PidUtil.presets.filter { it.header.isEmpty() && it.command != "0902" }

    fun forQuestion(name: String): Pair<String, List<Candidate>> {
        val n = name.lowercase()
        fun has(vararg words: String) = words.any { n.contains(it) }
        return when {
            has("דלת", "נעילה", "פתיחה", "אור", "אורות", "חלון", "חגורה",
                "מגב", "door", "lock", "light", "window") ->
                "גוף/לוח שעונים (בלי מנוע ובלי VIN)" to body
            has("צמיג", "לחץ אוויר", "tpms", "tyre", "tire") ->
                "TPMS/לוח שעונים" to tyres
            has("דלק", "מפלס", "קילומטראז", "fuel", "odometer") ->
                "לוח שעונים/תקני" to fuel
            has("מנוע", "שמן", "חום", "טמפרטורה", "יניקה", "גיר",
                "engine", "oil", "temp", "gear") ->
                "מנוע/תקני" to engine
            else -> "תקני בלבד (כל רכב)" to standard
        }
    }
}

/**
 * v1.9 mandatory live-verify challenge. Recording alone can be fooled
 * by a counter whose period aliases with regular cycle timing (the
 * 2026-12-27 false positives). Here the app asks for a random order
 * of states, one at a time, and the signal must actually BE in the
 * asked state after the user acts. Random order + human timing is
 * what a free-running counter cannot fake. Pure logic, unit-tested;
 * the Activity feeds it live values.
 */
class VerifyChallenge(private val steps: Int = 5, seed: Long = System.nanoTime()) {
    private val random = kotlin.random.Random(seed)
    /** Target states "A"/"B" in asked order. Repeats are allowed
     *  (asking for the same state twice defeats alternation timing);
     *  both states appear at least once. */
    val sequence: List<String> = buildList {
        repeat(steps) { add(if (random.nextBoolean()) "A" else "B") }
        if ("A" !in this) this[random.nextInt(size)] = "A"
        if ("B" !in this) this[random.nextInt(size)] = "B"
    }
    var index: Int = 0; private set
    var failures: Int = 0; private set
    val done: Boolean get() = index >= sequence.size
    val passed: Boolean get() = done && failures == 0
    fun currentTarget(): String? = sequence.getOrNull(index)
    /** User says "I did it" and this is the live value now.
     *  Returns true when the step matched the asked state. */
    fun confirm(value: Int, valueA: Int, valueB: Int): Boolean {
        val target = currentTarget() ?: return passed
        val expected = if (target == "A") valueA else valueB
        val ok = value == expected
        if (!ok) failures++
        index++
        return ok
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
