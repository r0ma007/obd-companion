package com.roman.obdcompanion

/**
 * Dashboard logic (v1.11.0, Roman: "ממש דשבוארד" — engine data,
 * fuel tank illustration with liters/%/missing/km-remaining,
 * battery illustration with voltage/charging). Pure functions,
 * unit-tested; drawing lives in DashboardViews.kt.
 *
 * Honesty rules, same as the rest of the app: km-remaining only
 * from real full-to-full consumption, charging state is labeled
 * as an inference from voltage, unsupported PIDs show "—".
 */
object DashboardLogic {

    /** Boost = MAP - barometric (kPa). Null unless both answered;
     *  negative at idle (vacuum) is real and shown as-is. */
    fun boostKpa(mapKpa: Double?, baroKpa: Double?): Double? =
        if (mapKpa != null && baroKpa != null) mapKpa - baroKpa else null

    enum class Battery { CHARGING, WEAK_CHARGE, OK_OFF, LOW_OFF, FLAT, UNKNOWN }

    /**
     * Charging inference from voltage (+ rpm when known). A running
     * alternator holds ~13.8-14.6 V; a resting full battery ~12.6 V.
     * This is an inference, and the UI says so.
     */
    fun batteryState(voltage: Double?, rpm: Double?): Battery {
        if (voltage == null || !voltage.isFinite()) return Battery.UNKNOWN
        val engineOn = (rpm ?: 0.0) > 400.0
        return when {
            voltage >= 13.2 -> Battery.CHARGING
            engineOn -> Battery.WEAK_CHARGE
            voltage >= 12.4 -> Battery.OK_OFF
            voltage >= 12.0 -> Battery.LOW_OFF
            else -> Battery.FLAT
        }
    }

    fun batteryLabel(state: Battery): String = when (state) {
        Battery.CHARGING -> "נטען"
        Battery.WEAK_CHARGE -> "מנוע עובד, טעינה חלשה?"
        Battery.OK_OFF -> "תקין, מנוע כבוי"
        Battery.LOW_OFF -> "נמוך, מנוע כבוי"
        Battery.FLAT -> "חלש מאוד"
        Battery.UNKNOWN -> "—"
    }

    /** Battery fill fraction for the illustration: resting voltage
     *  11.8 V = empty, 12.8 V = full; charging shows full. */
    fun batteryFill(voltage: Double?): Double? {
        if (voltage == null || !voltage.isFinite()) return null
        if (voltage >= 13.2) return 1.0
        return ((voltage - 11.8) / 1.0).coerceIn(0.0, 1.0)
    }

    /** Km remaining from real full-to-full consumption only.
     *  Null (UI: "אין נתון צריכה עדיין") until that exists. */
    fun rangeKm(liters: Double?, l100: Double?): Double? =
        if (liters != null && l100 != null && l100 > 0)
            liters / l100 * 100.0 else null

    /** Km since the latest recorded refuel, if odometer is known. */
    fun kmSinceRefuel(odometerKm: Double?, lastRefuelOdoKm: Double?): Double? {
        if (odometerKm == null || lastRefuelOdoKm == null) return null
        val d = odometerKm - lastRefuelOdoKm
        return if (d in 0.0..100_000.0) d else null
    }
}

/**
 * Change highlighting (v1.11.0, Roman: a changing value should be
 * colored, a different color each time, so the change is obvious).
 * Each key keeps its last value; on change it takes the next
 * palette slot (rotating) and stays highlighted for [holdMs].
 * First sighting is not a change. Pure logic; UI maps slot->color.
 */
class ChangeTracker(private val paletteSize: Int = 6,
                    private val holdMs: Long = 3_000L) {
    private data class Seen(val value: String, val slot: Int, val atMs: Long)
    private val seen = mutableMapOf<String, Seen>()
    private var nextSlot = 0

    /** Observe [value] for [key]; returns palette slot to highlight
     *  with, or null when unchanged / highlight expired. */
    fun observe(key: String, value: String, nowMs: Long): Int? {
        val prev = seen[key]
        if (prev == null) {
            seen[key] = Seen(value, -1, nowMs)
            return null
        }
        if (prev.value != value) {
            val slot = nextSlot % paletteSize
            nextSlot++
            seen[key] = Seen(value, slot, nowMs)
            return slot
        }
        return if (prev.slot >= 0 && nowMs - prev.atMs <= holdMs)
            prev.slot else null
    }

    fun reset() { seen.clear() }
}

/**
 * Raw OBD request/response ring buffer (v1.11.0, Roman: share a
 * raw log of the last few minutes so it can be analyzed instead
 * of screenshots). Bounded by age and size; plain text lines
 * "HH:mm:ss.SSS >> CMD" / "<< response". Mode 09 replies (VIN)
 * are redacted — the share must never carry VIN/MAC/webhook.
 */
object RawObdLog {
    const val MAX_AGE_MS = 5 * 60_000L
    const val MAX_LINES = 3_000
    private const val MAX_RX_CHARS = 500

    private data class Line(val atMs: Long, val text: String)
    private val lines = ArrayDeque<Line>()

    @Synchronized
    fun add(command: String, response: String, nowMs: Long) {
        val cmd = command.trim().uppercase()
        if (cmd.isEmpty()) return
        val rx = if (cmd.startsWith("09")) "[מוסתר — VIN]"
            else response.replace("\r", " ").replace("\n", " ")
                .trim().take(MAX_RX_CHARS)
        lines.addLast(Line(nowMs, "${stamp(nowMs)} >> $cmd"))
        lines.addLast(Line(nowMs, "${stamp(nowMs)} << $rx"))
        trim(nowMs)
    }

    @Synchronized
    fun text(nowMs: Long): String {
        trim(nowMs)
        return lines.joinToString("\n") { it.text }
    }

    @Synchronized
    fun size(nowMs: Long): Int { trim(nowMs); return lines.size }

    @Synchronized
    fun clear() = lines.clear()

    private fun trim(nowMs: Long) {
        while (lines.isNotEmpty() &&
            (nowMs - lines.first().atMs > MAX_AGE_MS ||
                lines.size > MAX_LINES)) lines.removeFirst()
    }

    private fun stamp(ms: Long): String =
        java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
            .format(java.util.Date(ms))
}
