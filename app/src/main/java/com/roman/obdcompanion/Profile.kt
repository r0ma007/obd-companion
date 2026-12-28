package com.roman.obdcompanion

import android.content.Context
import android.content.SharedPreferences

/** Editable vehicle profile + persistent tracking counters. */
class Profile(ctx: Context) {
    private val p: SharedPreferences = ctx.getSharedPreferences("profile", Context.MODE_PRIVATE)

    var vehicleName: String
        get() = p.getString("vehicleName", "Hyundai Kona 2023 1.6T")!!
        set(v) = p.edit().putString("vehicleName", v).apply()
    var tankLiters: Double
        get() = p.getFloat("tankLiters", 50f).toDouble() // Kona gen1 facelift 50 L (gen2: 47, editable)
        set(v) = p.edit().putFloat("tankLiters", v.toFloat()).apply()
    /**
     * Cluster sender reading (liters) on a truly full tank (v1.8.2).
     * Roman's Kona sender saturates at 47.2 on a full 50 L tank, so
     * display percent = sensor / this, display liters = percent x
     * tankLiters. The gap (tank - this) is derived, never stored.
     * Editable in vehicle settings; learned slowly from full fills.
     */
    var sensorFullLiters: Double
        get() = p.getFloat("sensorFullLiters", 47.2f).toDouble()
        set(v) = p.edit().putFloat("sensorFullLiters", v.toFloat()).apply()
    var fuelType: String // petrol | diesel
        get() = p.getString("fuelType", "petrol")!!
        set(v) = p.edit().putString("fuelType", v).apply()
    var odometerBaselineKm: Double
        get() = p.getFloat("odoBaseline", -1f).toDouble()
        set(v) = p.edit().putFloat("odoBaseline", v.toFloat()).apply()
    var adapterName: String
        get() = p.getString("adapterName", "")!!
        set(v) = p.edit().putString("adapterName", v).apply()
    var adapterMac: String
        get() = p.getString("adapterMac", "")!!
        set(v) = p.edit().putString("adapterMac", v).apply()
    var adapterTransport: String // classic | ble
        get() = p.getString("adapterTransport", "classic")!!
        set(v) = p.edit().putString("adapterTransport", v).apply()
    var hyundaiCluster: Boolean
        get() = p.getBoolean("hyundaiCluster", true)
        set(v) = p.edit().putBoolean("hyundaiCluster", v).apply()
    var autoStopMinutes: Int
        get() = p.getInt("autoStopMinutes", 10)
        set(v) = p.edit().putInt("autoStopMinutes", v.coerceIn(0, 60)).apply()
    /**
     * Auto-start when the adapter connects. Default ON since v1.3, but only
     * when the user never chose: a stored value (the profile dialog always
     * writes the checkbox on save) is an explicit choice and is never
     * overridden. The receiver still requires a chosen adapter.
     */
    var autoStartOnBt: Boolean
        get() = p.getBoolean("autoStartOnBt", true)
        set(v) = p.edit().putBoolean("autoStartOnBt", v).apply()
    val autoStartChosenExplicitly: Boolean get() = p.contains("autoStartOnBt")

    /**
     * Opening the app normally also starts tracking (v1.3.2), when
     * auto-start is on and an adapter is chosen — previously only
     * Automate/Tasker/ACL started it, and a normal open needed a
     * manual press. Can be turned off in the profile.
     */
    var startOnOpen: Boolean
        get() = p.getBoolean("startOnOpen", true)
        set(v) = p.edit().putBoolean("startOnOpen", v).apply()

    /**
     * Verbose diagnostics log (v1.6.4): full TX/RX for every poll
     * cycle. Off by default — the summary log (events + one line a
     * minute) is the norm; turn on only for deep diagnosis.
     */
    var verboseLog: Boolean
        get() = p.getBoolean("verboseLog", false)
        set(v) = p.edit().putBoolean("verboseLog", v).apply()

    // --- auto-start diagnostics (persist across restarts, no MAC stored) ---
    var diagLastAclAtMs: Long
        get() = p.getLong("diagLastAclAt", 0L)
        set(v) = p.edit().putLong("diagLastAclAt", v).apply()
    var diagLastAttemptAtMs: Long
        get() = p.getLong("diagLastAttemptAt", 0L)
        set(v) = p.edit().putLong("diagLastAttemptAt", v).apply()
    /** started | fgs_blocked | disabled | adapter_mismatch | no_adapter */
    var diagLastResult: String
        get() = p.getString("diagLastResult", "")!!
        set(v) = p.edit().putString("diagLastResult", v).apply()
    /** acl | external (Tasker/Automate/shortcut/broadcast) */
    var diagLastSource: String
        get() = p.getString("diagLastSource", "")!!
        set(v) = p.edit().putString("diagLastSource", v).apply()

    fun recordAutoStartAttempt(result: String, source: String) {
        diagLastAttemptAtMs = System.currentTimeMillis()
        diagLastResult = result
        diagLastSource = source
    }

    // --- last stop / crash diagnostics (why tracking ended) ---
    var diagLastStopAtMs: Long
        get() = p.getLong("diagLastStopAt", 0L)
        set(v) = p.edit().putLong("diagLastStopAt", v).apply()
    /** user | auto_stop | external | destroy | error | stale_connection */
    var diagLastStopReason: String
        get() = p.getString("diagLastStopReason", "")!!
        set(v) = p.edit().putString("diagLastStopReason", v).apply()
    var diagLastCrashAtMs: Long
        get() = p.getLong("diagLastCrashAt", 0L)
        set(v) = p.edit().putLong("diagLastCrashAt", v).apply()
    var diagLastCrash: String
        get() = p.getString("diagLastCrash", "")!!
        set(v) = p.edit().putString("diagLastCrash", v).apply()

    fun recordStop(reason: String) {
        diagLastStopAtMs = System.currentTimeMillis()
        diagLastStopReason = reason
    }
    fun recordCrash(summary: String) {
        diagLastCrashAtMs = System.currentTimeMillis()
        diagLastCrash = summary
    }

    /** Battery-exemption prompt shown once, not on every app open. */
    var batteryPromptShown: Boolean
        get() = p.getBoolean("batteryPromptShown", false)
        set(v) = p.edit().putBoolean("batteryPromptShown", v).apply()

    // --- tracking counters (persist across sessions) ---
    var distSinceRefuelKm: Double
        get() = p.getFloat("distSinceRefuel", 0f).toDouble()
        set(v) = p.edit().putFloat("distSinceRefuel", v.toFloat()).apply()
    var totalTrackedKm: Double
        get() = p.getFloat("totalTrackedKm", 0f).toDouble()
        set(v) = p.edit().putFloat("totalTrackedKm", v.toFloat()).apply()
    var lastFuelPct: Double
        get() = p.getFloat("lastFuelPct", -1f).toDouble()
        set(v) = p.edit().putFloat("lastFuelPct", v.toFloat()).apply()
    var lastOdometerKm: Double
        get() = p.getFloat("lastOdometerKm", -1f).toDouble()
        set(v) = p.edit().putFloat("lastOdometerKm", v.toFloat()).apply()
    /** Last-known fuel liters + when fuel/odometer were last read (v1.5):
     *  shown dimmed with age when disconnected, instead of resetting. */
    var lastFuelLiters: Double
        get() = p.getFloat("lastFuelLiters", -1f).toDouble()
        set(v) = p.edit().putFloat("lastFuelLiters", v.toFloat()).apply()
    var lastKnownAtMs: Long
        get() = p.getLong("lastKnownAt", 0L)
        set(v) = p.edit().putLong("lastKnownAt", v).apply()
    var lastRefuelAt: Long
        get() = p.getLong("lastRefuelAt", 0L)
        set(v) = p.edit().putLong("lastRefuelAt", v).apply()

    // --- last-known verified status values (v1.10.0): shown dimmed
    // on the car illustration when disconnected, with their age. ---
    var lastOilTempC: Double
        get() = p.getFloat("lastOilTempC", Float.NaN).toDouble()
        set(v) = p.edit().putFloat("lastOilTempC", v.toFloat()).apply()
    var lastInsideTempC: Double
        get() = p.getFloat("lastInsideTempC", Float.NaN).toDouble()
        set(v) = p.edit().putFloat("lastInsideTempC", v.toFloat()).apply()
    var lastOutsideTempC: Double
        get() = p.getFloat("lastOutsideTempC", Float.NaN).toDouble()
        set(v) = p.edit().putFloat("lastOutsideTempC", v.toFloat()).apply()
    var lastStatusAtMs: Long
        get() = p.getLong("lastStatusAt", 0L)
        set(v) = p.edit().putLong("lastStatusAt", v).apply()

    /** Last-known TPMS wheels "psi,temp;..." FL/FR/RR/RL + when. */
    var lastTpms: String
        get() = p.getString("lastTpms", "")!!
        set(v) = p.edit().putString("lastTpms", v).apply()
    var lastTpmsAtMs: Long
        get() = p.getLong("lastTpmsAt", 0L)
        set(v) = p.edit().putLong("lastTpmsAt", v).apply()

    var lastTpmsRaw: String
        get() = p.getString("lastTpmsRaw", "")!!
        set(v) = p.edit().putString("lastTpmsRaw", v).apply()

    /** Last raw experimental values, label\u0001value lines + when. */
    var lastExperimental: String
        get() = p.getString("lastExperimental", "")!!
        set(v) = p.edit().putString("lastExperimental", v).apply()
    var lastExperimentalAtMs: Long
        get() = p.getLong("lastExperimentalAt", 0L)
        set(v) = p.edit().putLong("lastExperimentalAt", v).apply()

    /** Last-known dashboard values (v1.11.0): "key=value;..." for
     *  voltage/coolant/intake/throttle/map/baro/ambient/oilStd/load,
     *  shown dimmed when disconnected. RPM/speed are not stored —
     *  a stale rpm would be a lie. */
    var lastDashboard: String
        get() = p.getString("lastDashboard", "")!!
        set(v) = p.edit().putString("lastDashboard", v).apply()
    var lastDashboardAtMs: Long
        get() = p.getLong("lastDashboardAt", 0L)
        set(v) = p.edit().putLong("lastDashboardAt", v).apply()
}
