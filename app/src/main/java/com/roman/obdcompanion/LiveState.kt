package com.roman.obdcompanion

/** Shared live snapshot updated by ObdService, read by UI. */
object LiveState {
    @Volatile var serviceRunning = false
    @Volatile var connected = false
    @Volatile var demo = false
    @Volatile var status = "לא מחובר"
    @Volatile var adapterLabel = ""
    /** Smoothed fuel for display/HA (see FuelSmoother); pct derives from it. */
    @Volatile var fuelPct: Double? = null
    @Volatile var fuelLiters: Double? = null
    /** Raw cluster/standard-PID liters, unsmoothed, for diagnostics/refuel logic. */
    @Volatile var fuelLitersRaw: Double? = null
    /** User pressed stop in this process: opening the app must not restart tracking. */
    @Volatile var userStoppedTracking = false
    @Volatile var speedKmh: Double? = null
    @Volatile var rpm: Double? = null
    @Volatile var coolantC: Double? = null
    @Volatile var coolantAtMs = 0L
    @Volatile var fuelRateLh: Double? = null
    @Volatile var mafGs: Double? = null
    @Volatile var voltage: Double? = null
    @Volatile var voltageAtMs = 0L
    @Volatile var odometerKm: Double? = null
    @Volatile var odometerSource = ""
    @Volatile var distSinceClearKm: Double? = null
    @Volatile var milOn: Boolean? = null
    @Volatile var storedDtcs: List<String> = emptyList()
    @Volatile var pendingDtcs: List<String> = emptyList()
    @Volatile var permanentDtcs: List<String> = emptyList()
    @Volatile var supportedPids: Set<Int> = emptySet()
    @Volatile var autoStopAtMs: Long = 0L
    @Volatile var sessionKm = 0.0
    @Volatile var sessionFuelL = 0.0
    @Volatile var lastUpdateMs = 0L
    /** When fuel was actually read (not any poll cycle) — HA updated_at. */
    @Volatile var fuelAtMs = 0L
    @Volatile var customValues: Map<String, String> = emptyMap()
    /** Status tab visible: TPMS is polled only then (v1.9.1). */
    @Volatile var statusTabVisible = false
    @Volatile var tpmsWheels: List<TpmsWheel>? = null
    @Volatile var tpmsRawHex = ""
    @Volatile var tpmsAtMs = 0L
    /** Last TPMS outcome for the status tab: "", "no_response", "sleeping". */
    @Volatile var tpmsState = ""
    /** Experimental candidates: label -> "value · hex" or "אין תשובה". */
    @Volatile var statusValues: Map<String, String> = emptyMap()
    /** When candidates were last polled (v1.11.6): frozen values
     *  must be visibly old, never passed off as a fresh scan. */
    @Volatile var statusValuesAtMs = 0L
    /** Verified status values on the car illustration (v1.10.0). */
    @Volatile var oilTempC: Double? = null
    /** Promoted verified (v1.11.6): gear/clutch 7E1 2201A4,
     *  brake switch 770 22BC06 byte4, evaporator 7B3 byte7. */
    @Volatile var gearCurrent: Int? = null
    @Volatile var gearTarget: Int? = null
    @Volatile var clutch1C: Double? = null
    @Volatile var clutch2C: Double? = null
    @Volatile var brakePressed: Boolean? = null
    @Volatile var evaporatorC: Double? = null
    @Volatile var insideTempC: Double? = null
    @Volatile var outsideTempC: Double? = null
    @Volatile var statusVerifiedAtMs = 0L
    /** Experimental section expanded: only then are its candidates polled. */
    @Volatile var experimentalVisible = false
    /** Dashboard standard PIDs (v1.11.0), polled while status tab
     *  is visible; null = not answered / not supported on this car. */
    @Volatile var intakeC: Double? = null
    @Volatile var throttlePct: Double? = null
    @Volatile var mapKpa: Double? = null
    @Volatile var baroKpa: Double? = null
    @Volatile var ambientC: Double? = null
    @Volatile var oilStdC: Double? = null
    @Volatile var engineLoadPct: Double? = null
    @Volatile var dashboardAtMs = 0L
    val log = StringBuilder()
    private var lastLogLine = ""
    private var lastLogAtMs = 0L
    fun addLog(line: String) {
        // Summary log (v1.6.4): an identical line repeated within a
        // minute (e.g. the same poll error every cycle) is one event,
        // not hundreds. Distinct lines are never suppressed.
        synchronized(log) {
            val now = System.currentTimeMillis()
            if (line == lastLogLine && now - lastLogAtMs < 60_000L) return
            lastLogLine = line; lastLogAtMs = now
            log.append(line).append('\n')
            if (log.length > 60000) log.delete(0, log.length - 60000)
        }
        // Persistent copy survives freeze/kill (sanitized in AppLog).
        AppLog.log(line.replace('\n', ' '))
    }
    fun logText(): String = synchronized(log) { log.toString() }
}
