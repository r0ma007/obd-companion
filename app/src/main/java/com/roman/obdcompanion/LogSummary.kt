package com.roman.obdcompanion

import java.util.Locale

/**
 * Summary log (v1.6.4): Roman — "הלוג גדול מידי".
 *
 * The old log recorded every ELM327 TX/RX, so one drive produced
 * thousands of PID lines and sharing it flooded the chat. Now the
 * default log is events + a one-line summary at most once a minute:
 *
 * - Raw TX/RX only for the first time each command is seen after a
 *   connect (init + first poll cycle), when a command changes state
 *   (OK -> NO DATA / error kind -> OK), or in verbose mode.
 * - Events (start/stop, connect/disconnect, parking, refuel, Home
 *   Assistant, DTC, crash) are logged by their callers as before.
 * - [formatSummary] builds the per-minute line from whatever values
 *   exist; missing values are omitted, never invented.
 *
 * Pure logic, unit-tested in LogSummaryTest. The stateful gate is a
 * process-wide object so repeated failed reconnect attempts (a new
 * Elm every 20 s while the car sleeps) do not re-log the same init
 * commands; ObdService resets it on tracking start and after a real
 * disconnect, so the first cycle after each connect is logged raw.
 */
object LogSummary {
    /** New persistent-log cap (was ~512 KB): a summary log stays small. */
    const val MAX_LOG_BYTES = 128_000

    /** Classify a raw ELM327 reply: "OK" or the error kind. */
    fun responseState(response: String): String {
        val r = response.uppercase().replace(">", " ").trim()
        return when {
            r.isEmpty() -> "EMPTY"
            "NO DATA" in r -> "NO DATA"
            "CAN ERROR" in r -> "CAN ERROR"
            "UNABLE TO CONNECT" in r -> "UNABLE TO CONNECT"
            "BUS INIT" in r && "ERROR" in r -> "BUS INIT ERROR"
            "STOPPED" in r -> "STOPPED"
            r == "?" || r.endsWith(" ?") -> "?"
            // UDS negative response 7F <service> <nrc>, plain or spaced.
            Regex("""\b7F\s?[0-9A-F]{2}\s?[0-9A-F]{2}\b""").containsMatchIn(r) -> "7F"
            "ERROR" in r -> "ERROR"
            else -> "OK"
        }
    }

    /**
     * Stateful TX/RX gate. [shouldLog] returns true for the first
     * sighting of a command, for a state change of a known command,
     * and always in verbose mode. State is updated either way, so
     * turning verbose off does not burst first-sighting lines.
     */
    class TxRxGate {
        private val stateByCommand = mutableMapOf<String, String>()

        @Synchronized
        fun shouldLog(command: String, response: String, verbose: Boolean): Boolean {
            val cmd = command.uppercase().replace(" ", "").trim()
            if (cmd.isEmpty()) return false
            val state = responseState(response)
            val previous = stateByCommand.put(cmd, state)
            return verbose || previous == null || previous != state
        }

        @Synchronized
        fun reset() = stateByCommand.clear()
    }

    /** Process-wide gate used by Elm.cmd (see class doc). */
    val txRxGate = TxRxGate()

    /**
     * One summary line from the values that exist, e.g.
     * "Summary: speed 0-42 km/h, fuel 20.5L (43%), odo 41208km,
     * voltage 14.3V, coolant 87C". Null when nothing is known.
     */
    fun formatSummary(
        speedMinKmh: Double?, speedMaxKmh: Double?,
        fuelLiters: Double?, fuelPct: Double?,
        odometerKm: Double?, voltage: Double?, coolantC: Double?
    ): String? {
        val parts = mutableListOf<String>()
        if (speedMinKmh != null && speedMaxKmh != null) {
            val lo = speedMinKmh.toInt(); val hi = speedMaxKmh.toInt()
            parts += if (lo == hi) "speed $lo km/h" else "speed $lo-$hi km/h"
        }
        if (fuelLiters != null) {
            val pct = fuelPct?.let { " (${"%.0f".format(Locale.US, it)}%)" } ?: ""
            parts += "fuel ${"%.1f".format(Locale.US, fuelLiters)}L$pct"
        }
        if (odometerKm != null) parts += "odo ${"%.0f".format(Locale.US, odometerKm)}km"
        if (voltage != null) parts += "voltage ${"%.1f".format(Locale.US, voltage)}V"
        if (coolantC != null) parts += "coolant ${"%.0f".format(Locale.US, coolantC)}C"
        return if (parts.isEmpty()) null else "Summary: " + parts.joinToString(", ")
    }

    /** Share header: version first, so a shared log names its build. */
    fun header(
        versionName: String, versionCode: Long, dateText: String,
        adapterLabel: String, pids: String, autoStartDiag: String,
        verbose: Boolean, bodyBytes: Int, bodyLines: Int
    ): String = buildString {
        append("OBD log — app $versionName ($versionCode), $dateText\n")
        append("Adapter: ${adapterLabel.ifEmpty { "not chosen" }}\n")
        append("PIDs: ${pids.ifEmpty { "(not scanned yet)" }}\n")
        append(autoStartDiag).append('\n')
        append(
            "Log mode: ${if (verbose) "verbose (full TX/RX)" else "summary (events + 1/min)"}" +
                " · ${bodyBytes / 1024} KB · $bodyLines lines"
        )
    }

    /**
     * Trim an oversized log (e.g. the ~512 KB file from before
     * v1.6.4) to the newest lines fitting [capBytes], with a marker
     * line. The last crash / tracking-stopped lines are preserved
     * after the marker even if they fall in the dropped part, so an
     * upgrade never erases why tracking last ended.
     */
    fun trimToCap(text: String, capBytes: Int = MAX_LOG_BYTES): String {
        if (text.toByteArray(Charsets.UTF_8).size <= capBytes) return text
        val marker = "[log trimmed to the last ~${capBytes / 1024}KB; older lines dropped]"
        val lines = text.split('\n')
        val budget = capBytes - marker.length - 512 // room for preserved lines
        val kept = ArrayDeque<String>()
        var used = 0
        for (line in lines.asReversed()) {
            val cost = line.toByteArray(Charsets.UTF_8).size + 1
            if (used + cost > budget && kept.isNotEmpty()) break
            kept.addFirst(line); used += cost
        }
        val keptSet = kept.toSet()
        val preserved = listOfNotNull(
            lines.lastOrNull { "CRASH" in it },
            lines.lastOrNull { "Tracking stopped" in it }
        ).filter { it !in keptSet }.distinct()
        return buildString {
            append(marker).append('\n')
            preserved.forEach { append(it).append('\n') }
            append(kept.joinToString("\n"))
        }
    }
}
