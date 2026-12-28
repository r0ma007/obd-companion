package com.roman.obdcompanion

/**
 * TPMS decode (v1.9.1) from the Torque formulas Roman sent
 * 2026-12-27: header 7A0, command 22C00B, payload is the bytes
 * after the 62 C0 0B echo. Torque letters count from the first
 * payload byte (A = payload[0]), so E=4, F=5, I=8, J=9, M=12, N=13,
 * Q=16, R=17. Pressure PSI = byte * 0.2, temperature C = byte - 50.
 * Wheel order FL/FR/RR/RL was validated against the cluster
 * 2026-12-28 (FL 32, FR 31 low, rears 32; the cluster truncates
 * the app's 32.4/31.6/32.2).
 */
data class TpmsWheel(val label: String, val psi: Double, val tempC: Int) {
    val bar: Double get() = psi * 0.0689476
}

object Tpms {
    const val HEADER = "7A0"
    const val COMMAND = "22C00B"

    // label to (pressure index, temperature index) in payload.
    private val WHEELS = listOf(
        "קדמי שמאלי" to (4 to 5),    // E, F
        "קדמי ימני" to (8 to 9),     // I, J
        "אחורי ימני" to (12 to 13),  // M, N
        "אחורי שמאלי" to (16 to 17)  // Q, R
    )

    /** Null when the payload is too short to hold all four wheels. */
    fun decode(payload: List<Int>): List<TpmsWheel>? {
        if (payload.size < 18) return null
        return WHEELS.map { (label, idx) ->
            TpmsWheel(label, payload[idx.first] * 0.2, payload[idx.second] - 50)
        }
    }

    /** Sleeping sensors report zeros (0 PSI, -50 C) until the car moves. */
    fun allSleeping(wheels: List<TpmsWheel>): Boolean =
        wheels.all { it.psi == 0.0 }

    /** Persist last-known wheels across sessions: "psi,temp;..." */
    fun encode(wheels: List<TpmsWheel>): String =
        wheels.joinToString(";") { "%.1f,%d".format(java.util.Locale.US, it.psi, it.tempC) }

    fun decodeSaved(saved: String): List<TpmsWheel>? {
        val parts = saved.split(";").filter { it.isNotBlank() }
        if (parts.size != 4) return null
        return try {
            parts.mapIndexed { i, part ->
                val (psi, temp) = part.split(",")
                TpmsWheel(WHEELS[i].first, psi.toDouble(), temp.toInt())
            }
        } catch (_: Exception) { null }
    }
}
