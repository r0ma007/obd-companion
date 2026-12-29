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
data class TpmsWheel(val label: String, val psi: Double, val tempC: Int,
                     /** Sensor reported zeros (sleeping). psi/tempC then
                      *  hold last-known values, or are meaningless when
                      *  hasValue is false. Never display 0 PSI / -50 C. */
                     val sleeping: Boolean = false,
                     val hasValue: Boolean = true) {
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
            val p = payload[idx.first]; val t = payload[idx.second]
            val sleeping = p == 0 && t == 0
            TpmsWheel(label, p * 0.2, t - 50,
                sleeping = sleeping, hasValue = !sleeping)
        }
    }

    /** Sleeping sensors report zeros (0 PSI, -50 C) until the car moves.
     *  2026-12-29: three wheels zero, only RR live — per-wheel, not all. */
    fun allSleeping(wheels: List<TpmsWheel>): Boolean =
        wheels.all { it.sleeping }
    fun anySleeping(wheels: List<TpmsWheel>): Boolean =
        wheels.any { it.sleeping }

    /** Sleeping wheel keeps its last-known value (marked sleeping);
     *  with no last-known it stays hasValue=false ("אין נתון"). */
    fun mergeSleeping(new: List<TpmsWheel>,
                      last: List<TpmsWheel>?): List<TpmsWheel> =
        new.mapIndexed { i, w ->
            if (!w.sleeping) w
            else last?.getOrNull(i)?.takeIf { it.hasValue }
                ?.copy(sleeping = true) ?: w
        }

    /** Persist last-known wheels across sessions: "psi,temp;..." */
    fun encode(wheels: List<TpmsWheel>): String =
        wheels.joinToString(";") {
            if (it.hasValue) "%.1f,%d".format(java.util.Locale.US, it.psi, it.tempC)
            else "x" }

    fun decodeSaved(saved: String): List<TpmsWheel>? {
        val parts = saved.split(";").filter { it.isNotBlank() }
        if (parts.size != 4) return null
        return try {
            parts.mapIndexed { i, part ->
                if (part == "x") TpmsWheel(WHEELS[i].first, 0.0, -50,
                    sleeping = true, hasValue = false)
                else {
                    val (psi, temp) = part.split(",")
                    TpmsWheel(WHEELS[i].first, psi.toDouble(), temp.toInt())
                }
            }
        } catch (_: Exception) { null }
    }
}
