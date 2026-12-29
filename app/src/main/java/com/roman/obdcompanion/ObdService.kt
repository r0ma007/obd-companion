package com.roman.obdcompanion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import kotlin.math.abs

/**
 * Adapter ownership lease for the PID Explorer (v1.8.0). Replaces the
 * old boolean hold, which a crashed/closed Explorer could leave set
 * forever (dashboard polling frozen, watchdog suppressed) and which
 * any stale screen could clear under a newer owner.
 *
 * Each [acquire] mints a new generation token and supersedes the
 * previous lease: the old token can no longer renew or release, so a
 * dying Explorer instance cannot steal the adapter back from, or
 * release it under, its successor. The lease expires [TTL_MS] after
 * the last acquire/renew, so a holder that stops renewing (crash,
 * process death of its screen, forgotten release) loses the adapter
 * on its own and normal polling resumes. Renewing an expired lease
 * fails — the holder must re-acquire and get a fresh token.
 *
 * All operations are synchronized; callers are the Explorer UI
 * thread and the service poll thread.
 */
internal class ExplorerLease(
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    private var generation = 0L
    private var currentToken = 0L // 0 = no lease
    private var expiresAtMs = 0L

    @Synchronized fun acquire(): Long {
        generation++
        if (generation == 0L) generation = 1L // never mint the "no lease" token
        currentToken = generation
        expiresAtMs = nowMs() + TTL_MS
        return currentToken
    }

    /** True only for the current, unexpired token; extends from now. */
    @Synchronized fun renew(token: Long): Boolean {
        if (token == 0L || token != currentToken) return false
        val now = nowMs()
        if (now >= expiresAtMs) { clearLocked(); return false }
        expiresAtMs = now + TTL_MS
        return true
    }

    /** Releasing a stale token is a no-op: it must not free a newer lease. */
    @Synchronized fun release(token: Long) {
        if (token != 0L && token == currentToken) clearLocked()
    }

    @Synchronized fun held(): Boolean {
        if (currentToken == 0L) return false
        if (nowMs() >= expiresAtMs) { clearLocked(); return false }
        return true
    }

    /** Unconditional clear (service shutdown). The generation counter
     *  keeps advancing, so tokens minted before the clear stay stale. */
    @Synchronized fun clear() = clearLocked()

    private fun clearLocked() { currentToken = 0L; expiresAtMs = 0L }

    companion object { const val TTL_MS = 90_000L }
}

class ObdService : Service() {
    companion object {
        const val ACTION_START = "com.roman.obdcompanion.SERVICE_START"
        const val ACTION_STOP = "com.roman.obdcompanion.SERVICE_STOP"
        const val EXTRA_DEMO = "demo"
        const val RECONNECT_RETRY_MS = 20_000L
        /** No ECU answer for this long while "connected" = stale link, reconnect. */
        const val STALE_RESPONSE_MS = 90_000L
        val BITMAP_COMMANDS = setOf("0100", "0120", "0140", "0160", "0180")
        @Volatile var instance: ObdService? = null
        @Volatile var requestDtcRefresh = false
        /**
         * PID Explorer borrows the connection under a lease (v1.8.0,
         * see [ExplorerLease]): while held, dashboard polling pauses.
         * The Explorer must renew well inside the 90 s TTL (e.g. every
         * 30 s) and release with its token when done; if it dies, the
         * lease expires and polling/watchdog resume on their own.
         */
        private val explorerLease = ExplorerLease()
        /** Take (or take over) the adapter; returns the lease token. */
        fun acquireExplorerLease(): Long = explorerLease.acquire()
        /** Extend the lease; false = token stale/expired, re-acquire. */
        fun renewExplorerLease(token: Long): Boolean = explorerLease.renew(token)
        /** Give the adapter back; a stale token releases nothing. */
        fun releaseExplorerLease(token: Long) = explorerLease.release(token)
        /** True while a live (unexpired) Explorer lease owns the adapter. */
        fun explorerHeld(): Boolean = explorerLease.held()
        @Volatile var activeElm: Elm? = null
        @Volatile var requestClearCodes = false

        /** Returns false when Android blocked the foreground-service start. */
        fun start(ctx: Context, demo: Boolean = false): Boolean {
            LiveState.userStoppedTracking = false
            val i = Intent(ctx, ObdService::class.java).setAction(ACTION_START).putExtra(EXTRA_DEMO, demo)
            return try { ctx.startForegroundService(i); true } catch (e: Exception) {
                LiveState.addLog("startForegroundService failed: ${e.javaClass.simpleName}")
                false
            }
        }
        /**
         * [manual] = the user pressed stop (UI/notification): opening
         * the app again in this process must not restart tracking.
         */
        fun stop(ctx: Context, manual: Boolean = false) {
            if (manual) LiveState.userStoppedTracking = true
            val i = Intent(ctx, ObdService::class.java).setAction(ACTION_STOP)
                .putExtra(EXTRA_STOP_REASON, if (manual) "user" else "external")
            try { ctx.startService(i) }
            catch (e: Exception) { instance?.shutdown(if (manual) "user" else "external") }
        }
        const val EXTRA_STOP_REASON = "stop_reason"
    }

    private lateinit var profile: Profile
    private lateinit var store: Store
    @Volatile private var running = false
    @Volatile private var demoMode = false
    private var worker: Thread? = null
    private var transport: Transport? = null
    private var sessionStartMs = 0L
    private var lastTickMs = 0L
    private var lastSpeedKmh: Double? = null
    private var lastOdoKm: Double? = null
    private var firstFuelThisSession = true
    private val fuelSmoother = FuelSmoother()
    @Volatile private var lastGoodResponseMs = 0L
    @Volatile private var stopReason = "destroy"
    // Generation counter (review 1.3.2): shutdown only flagged
    // running=false, so stop+start (demo<->tracking) could leave the old
    // worker alive next to the new one — two pollers on one adapter.
    // Every worker captures its generation and exits when it changes.
    private val lifecycleLock = Object()
    @Volatile private var generation = 0
    private fun isCurrent(gen: Int) = running && gen == generation
    @Volatile private var fuelReadThisSession = false
    @Volatile private var wasConnectedThisSession = false
    // Parking capture state per connection (v1.6.3): a drive that ends
    // with the car sleeping must still produce a parking record.
    @Volatile private var droveThisConnection = false
    @Volatile private var parkingCapturedThisConnection = false
    @Volatile private var pendingParkingSinceMs = 0L
    // Engine-off parking trigger (v1.7.0): provisional capture at
    // switch-off, confirmed only if the engine stays off.
    private val engineOff = EngineOffDetector()
    @Volatile private var lastClusterFuelAtMs = 0L
    @Volatile private var lastOdoAtMs = 0L
    @Volatile private var lastSpeedAtMs = 0L
    @Volatile private var lastFuelRateAtMs = 0L
    @Volatile private var lastMafAtMs = 0L
    private var lastHaCheckMs = 0L
    private var haSentThisConnection = false
    // Summary log (v1.6.4): one line a minute + connect-failure and
    // cluster-validity transitions, instead of every poll cycle.
    private var lastSummaryMs = 0L
    private var summarySpeedMin: Double? = null
    private var summarySpeedMax: Double? = null
    private var lastConnectFailKind = ""
    private var clusterFuelValid: Boolean? = null
    private var lastNotificationText = ""
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    // Deferred final stop (v1.6.5): shutdown started a parking capture
    // search; the FGS stays alive (location type) until the search
    // finishes or the hard timeout fires, so Android does not starve
    // GPS samples to a background app without background-location
    // permission. A new start cancels the wait; a second stop ends it.
    @Volatile private var awaitingParkingCapture = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val parkingDeferTimeout = Runnable {
        synchronized(lifecycleLock) {
            if (awaitingParkingCapture && !running) {
                LiveState.addLog("Parking capture wait timed out — closing service")
                finalizeStopLocked()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        AppLog.init(this); CrashLog.install(this)
        profile = Profile(this); store = Store(this)
        createChannel()
        // Retry a queued Home Assistant payload when the network returns.
        try {
            val cm = getSystemService(ConnectivityManager::class.java)
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { HaSender.flushPending(this@ObdService, force = true) }
            }
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (_: Exception) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                val reason = intent.getStringExtra(EXTRA_STOP_REASON) ?: "external"
                if (reason == "user") LiveState.userStoppedTracking = true
                shutdown(reason)
                return START_NOT_STICKY
            }
            else -> {
                // startForeground on EVERY start command: a second
                // startForegroundService while already running still
                // owes Android a startForeground call in time.
                val fgOk = startForegroundCompat(buildNotification("מתחיל מעקב…"))
                synchronized(lifecycleLock) {
                    if (!running) {
                        if (!fgOk) {
                            LiveState.addLog("startForeground failed — not starting tracking")
                            LiveState.status = "ההפעלה נחסמה על ידי המערכת"
                            // A parking search may still be finishing;
                            // its timeout/callback closes the service.
                            if (!awaitingParkingCapture) stopSelf()
                            return START_NOT_STICKY
                        }
                        // New session supersedes a deferred parking stop:
                        // the search keeps running, its callback will
                        // see running=true and not close anything.
                        if (awaitingParkingCapture) {
                            awaitingParkingCapture = false
                            mainHandler.removeCallbacks(parkingDeferTimeout)
                            LiveState.addLog("Tracking restarted during parking search — deferred stop cancelled")
                        }
                        demoMode = intent?.getBooleanExtra(EXTRA_DEMO, false) ?: false
                        running = true
                        val gen = ++generation
                        stopReason = "destroy"
                        LiveState.serviceRunning = true
                        LiveState.demo = demoMode
                        sessionStartMs = System.currentTimeMillis()
                        // No stale values from a previous session/demo:
                        // they froze the UI and could be sent to HA as
                        // if current.
                        LiveState.sessionKm = 0.0; LiveState.sessionFuelL = 0.0
                        LiveState.fuelLiters = null; LiveState.fuelPct = null
                        LiveState.fuelLitersRaw = null; LiveState.speedKmh = null
                        LiveState.rpm = null; LiveState.coolantC = null
                        LiveState.fuelRateLh = null; LiveState.mafGs = null
                        LiveState.voltage = null; LiveState.odometerKm = null
                        LiveState.odometerSource = ""; LiveState.milOn = null
                        LiveState.storedDtcs = emptyList(); LiveState.pendingDtcs = emptyList()
                        LiveState.permanentDtcs = emptyList(); LiveState.supportedPids = emptySet()
                        LiveState.customValues = emptyMap(); LiveState.lastUpdateMs = 0L
                        LiveState.connected = false; LiveState.autoStopAtMs = 0L
                        firstFuelThisSession = true
                        fuelReadThisSession = false
                        wasConnectedThisSession = false
                        droveThisConnection = false; parkingCapturedThisConnection = false
                        pendingParkingSinceMs = 0L; HaSender.carConnected = false
                        engineOff.reset()
                        lastOdoKm = null; lastSpeedKmh = null
                        lastClusterFuelAtMs = 0L; lastHaCheckMs = 0L; haSentThisConnection = false
                        requestClearCodes = false; requestDtcRefresh = false
                        fuelSmoother.reset()
                        RefuelManager.resetSession()
                        if (!demoMode) RefuelManager.migrateLegacyPending(this)
                        // Flush a queued final payload as-is: updated_at
                        // inside it is the original reading time (v1.6.3).
                        if (!demoMode) HaSender.flushPending(this)
                        // First cycle after connect logs raw TX/RX.
                        LogSummary.txRxGate.reset()
                        lastConnectFailKind = ""; clusterFuelValid = null
                        LiveState.addLog("Tracking started (demo=$demoMode)")
                        worker = Thread { workerMain(gen) }.apply { isDaemon = true; start() }
                    }
                }
            }
        }
        return START_STICKY
    }

    private fun startForegroundCompat(n: Notification): Boolean {
        // connectedDevice always; location only when the user granted
        // it (Android 14+ throws otherwise) — needed so the parking
        // location search can run after disconnect (v1.4).
        if (Build.VERSION.SDK_INT >= 34) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            if (ParkingManager.hasLocationPermission(this))
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            try { startForeground(1, n, type); return true } catch (_: Exception) {}
            try {
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                return true
            } catch (_: Exception) {}
        }
        return try { startForeground(1, n); true }
        catch (e: Exception) {
            LiveState.addLog("startForeground failed: ${e.javaClass.simpleName}")
            false
        }
    }

    /**
     * Worker entry: a dying worker must never leave a zombie service
     * (notification up, values frozen, serviceRunning=true) — that is
     * one way tracking "froze" mid-drive. Log, record, shut down clean.
     */
    private fun workerMain(gen: Int) {
        try {
            runLoop(gen)
        } catch (e: Throwable) {
            LiveState.addLog("worker died: ${e.javaClass.simpleName}: ${e.message}")
            try { Profile(this).recordCrash("worker: ${e.javaClass.simpleName}: ${e.message}") } catch (_: Exception) {}
            if (isCurrent(gen)) shutdown("error")
        }
    }

    /** Final stop after a deferred parking search. Caller holds lifecycleLock. */
    private fun finalizeStopLocked() {
        awaitingParkingCapture = false
        mainHandler.removeCallbacks(parkingDeferTimeout)
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        if (instance == this) instance = null
        stopSelf()
    }

    private fun onParkingCaptureFinished() {
        synchronized(lifecycleLock) {
            if (awaitingParkingCapture && !running) {
                LiveState.addLog("Parking capture finished — closing service")
                finalizeStopLocked()
            }
        }
    }

    fun shutdown(reason: String = stopReason) {
        synchronized(lifecycleLock) {
            // The adapter goes away with the service: no Explorer lease
            // may outlive it into the next session (v1.8.0). Cleared
            // before the early returns so every shutdown path drops it.
            explorerLease.clear()
            if (!running && instance == null) return
            // Second stop while waiting for a parking search: the user
            // wants out now; close immediately (record already saved).
            if (!running && awaitingParkingCapture) { finalizeStopLocked(); return }
            generation++ // any worker from this session exits its loops
            stopReason = reason
            try { profile.recordStop(reason) } catch (_: Exception) {}
            LiveState.addLog("Tracking stopped ($reason)")
            // Final Home Assistant update — only a level actually read
            // this session, never a stale/demo value. Percent derives
            // from the liters sent.
            if (!demoMode && fuelReadThisSession) {
                val disp = UiLogic.displayFuel(LiveState.fuelLiters,
                    profile.tankLiters, profile.sensorFullLiters)
                HaSender.maybeSend(this, disp?.liters, disp?.pct,
                    LiveState.odometerKm, reason = HaLogic.Reason.FINAL,
                    readingAtMs = LiveState.fuelAtMs)
                // Fresh parked baseline for between-session refuel
                // detection (raw, unsmoothed).
                LiveState.fuelLitersRaw?.let {
                    profile.lastFuelPct = (it / profile.sensorFullLiters * 100.0).coerceIn(0.0, 100.0)
                }
            }
            // Manual/external stop at standstill = parking starts now
            // (v1.4). Disconnect already captured? Dedupe merges it.
            var deferStopForCapture = false
            if (!demoMode && !parkingCapturedThisConnection &&
                (ParkingManager.hasProvisional ||
                (wasConnectedThisSession && LiveState.connected &&
                    (reason == "user" || reason == "external") &&
                    (LiveState.speedKmh ?: 0.0) <= 10.0) ||
                 // Auto-stop after a drive whose disconnect was at speed
                 // or with a stale speed: parking starts at disconnect.
                 (pendingParkingSinceMs > 0 || droveThisConnection))) {
                // v1.6.5: if a location search actually starts (or one
                // is already running), keep the FGS alive until it
                // finishes — after stopSelf, Android starves GPS to a
                // background app without background-location permission
                // and the parking would end up time-only. Skipped or
                // instant captures never defer.
                val searching = ParkingManager.capture(this, "auto",
                    if (pendingParkingSinceMs > 0) pendingParkingSinceMs
                    else System.currentTimeMillis()) { onParkingCaptureFinished() }
                deferStopForCapture = ParkingLogic.deferShutdownForCapture(searching)
                parkingCapturedThisConnection = true
                droveThisConnection = false
                pendingParkingSinceMs = 0L
                wasConnectedThisSession = false
            }
            HaSender.carConnected = false
            running = false
            requestClearCodes = false; requestDtcRefresh = false
            LiveState.serviceRunning = false; LiveState.connected = false; LiveState.autoStopAtMs = 0
            clearLiveOnlyValues()
            LiveState.status = "המעקב הופסק"
            try { transport?.close() } catch (_: Exception) {}
            transport = null
            if (sessionStartMs > 0) {
                if (!demoMode) store.addSession(sessionStartMs, System.currentTimeMillis(),
                    LiveState.sessionKm, LiveState.sessionFuelL)
                sessionStartMs = 0
            }
            if (deferStopForCapture) {
                // Stay foreground (location type) until the capture
                // callback or the hard timeout closes the service.
                awaitingParkingCapture = true
                LiveState.status = "מאתר מיקום חניה…"
                lastNotificationText = ""
                startForegroundCompat(buildNotification("מאתר מיקום חניה…"))
                mainHandler.removeCallbacks(parkingDeferTimeout)
                mainHandler.postDelayed(parkingDeferTimeout,
                    ParkingLogic.CAPTURE_DEFER_TIMEOUT_MS)
                LiveState.addLog("Service stays foreground until parking capture finishes")
            } else {
                finalizeStopLocked()
            }
        }
    }

    override fun onDestroy() {
        try {
            networkCallback?.let { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) }
        } catch (_: Exception) {}
        mainHandler.removeCallbacks(parkingDeferTimeout)
        awaitingParkingCapture = false
        if (running) shutdown(); super.onDestroy()
    }

    // ---------------- main loop ----------------
    private fun runLoop(gen: Int) {
        if (demoMode) { demoLoop(gen); return }
        var backoffMs = 2000L
        while (isCurrent(gen)) {
            val mac = profile.adapterMac
            if (mac.isEmpty()) {
                setStatus("לא נבחר מתאם — פתח את האפליקציה ובחר מתאם")
                logConnectFail("no adapter chosen")
                if (!waitOrAutoStop(gen)) break
                continue
            }
            setStatus("מתחבר ל${profile.adapterName.ifEmpty { mac }}…")
            val t: Transport = if (profile.adapterTransport == "ble") BleTransport(this) else ClassicTransport(this)
            if (isCurrent(gen)) transport = t
            val elm = Elm(t)
            elm.onDisconnect = { LiveState.connected = false }
            val ok = try { t.connect(mac, elm) } catch (e: Exception) { false }
            if (!ok) {
                setStatus("המתאם לא זמין — מנסה שוב")
                logConnectFail("adapter not reachable")
                try { t.close() } catch (_: Exception) {}
                if (!waitOrAutoStop(gen)) break
                Thread.sleep(backoffMs); backoffMs = minOf(backoffMs * 2, 30000)
                continue
            }
            backoffMs = 2000
            if (!elm.init()) {
                setStatus("המתאם מחובר אבל הרכב לא עונה — בדוק סוויץ׳")
                logConnectFail("adapter connected, car not answering")
                try { t.close() } catch (_: Exception) {}
                if (!waitOrAutoStop(gen)) break
                Thread.sleep(5000); continue
            }
            lastConnectFailKind = ""
            LiveState.addLog("Connected to adapter (${profile.adapterTransport})")
            LiveState.connected = true
            wasConnectedThisSession = true
            // droveThisConnection is session-level: a reconnect at
            // parking speed must not erase the drive that just happened.
            pendingParkingSinceMs = 0L // reconnected: not parked after all
            if (!demoMode) RefuelManager.resetSession() // refuel during disconnect counts
            HaSender.carConnected = true
            if (!demoMode) HaSender.flushPending(this) // queued value, original updated_at
            LiveState.autoStopAtMs = 0
            LiveState.adapterLabel = profile.adapterName.ifEmpty { mac }
            setStatus("מחובר לרכב")
            val supported = elm.discoverPids()
            LiveState.supportedPids = supported
            LiveState.addLog("Supported PIDs: " + supported.sorted().joinToString(" ") { "%02X".format(it) })
            refreshDtcs(elm)
            pollLoop(elm, supported, gen)
            if (!isCurrent(gen)) { try { t.close() } catch (_: Exception) {}; break }
            LiveState.addLog("Disconnected from adapter" +
                (elm.disconnectedReason?.let { " ($it)" } ?: ""))
            // Next connect logs its first cycle raw again.
            LogSummary.txRxGate.reset()
            clusterFuelValid = null
            // Adapter disconnected: final HA level (only if read this
            // session; shutdown's final send dedups against this one).
            if (fuelReadThisSession) {
                val disp = UiLogic.displayFuel(LiveState.fuelLiters,
                    profile.tankLiters, profile.sensorFullLiters)
                HaSender.maybeSend(this, disp?.liters, disp?.pct,
                    LiveState.odometerKm, reason = HaLogic.Reason.FINAL,
                    readingAtMs = LiveState.fuelAtMs)
            }
            haSentThisConnection = false
            val speedAtDisconnect = LiveState.speedKmh
            LiveState.connected = false
            HaSender.carConnected = false
            clearLiveOnlyValues()
            // Parking after a drive (v1.6.3): capture on disconnect
            // even when the speed reading is stale (car slept at home,
            // watchdog ended polling) or the socket died silently.
            // Only a fresh speed above standstill defers to auto-stop.
            if (!demoMode && !parkingCapturedThisConnection && ParkingManager.hasProvisional) {
                // Disconnect confirms the engine-off candidate; its
                // fixes were collected in the car at switch-off.
                ParkingManager.confirmProvisional(this)
                engineOff.clearCandidate()
                parkingCapturedThisConnection = true
                droveThisConnection = false
                wasConnectedThisSession = false
                LiveState.addLog("Parking captured at engine-off (confirmed by disconnect)")
            } else if (!demoMode && !parkingCapturedThisConnection) {
                val freshSpeed = System.currentTimeMillis() - lastSpeedAtMs < 60_000L
                when (ParkingLogic.captureDecision(droveThisConnection, freshSpeed, speedAtDisconnect)) {
                    ParkingLogic.CaptureDecision.CAPTURE -> {
                        ParkingManager.capture(this, "auto", System.currentTimeMillis())
                        parkingCapturedThisConnection = true
                        droveThisConnection = false
                        wasConnectedThisSession = false
                    }
                    ParkingLogic.CaptureDecision.PENDING -> {
                        pendingParkingSinceMs = System.currentTimeMillis()
                        LiveState.addLog("Parking capture deferred: last speed above standstill, pending until reconnect/auto-stop")
                        AppLog.log("Parking capture deferred: last speed ${speedAtDisconnect} km/h fresh=$freshSpeed")
                    }
                    ParkingLogic.CaptureDecision.NONE -> {
                        LiveState.addLog("Parking capture skipped: no drive this connection")
                        AppLog.log("Parking capture skipped: no drive this connection")
                    }
                }
            }
            engineOff.reset()
            try { t.close() } catch (_: Exception) {}
            if (!isCurrent(gen)) break
            setStatus("החיבור נותק — מנסה להתחבר שוב")
            if (!waitOrAutoStop(gen)) break
        }
        if (isCurrent(gen)) shutdown("auto_stop")
    }

    /**
     * While disconnected: retry the connection every
     * [RECONNECT_RETRY_MS], but give up (return false) once the
     * auto-stop deadline from the first disconnect passes. Before
     * v1.3.2 this waited out the whole auto-stop period without a
     * single reconnect attempt, so one mid-drive disconnect froze
     * tracking until the service expired.
     */
    private fun waitOrAutoStop(gen: Int): Boolean {
        val mins = profile.autoStopMinutes
        if (mins > 0 && LiveState.autoStopAtMs == 0L) {
            LiveState.autoStopAtMs = System.currentTimeMillis() + mins * 60_000L
            updateNotification()
        }
        val retryAt = System.currentTimeMillis() + RECONNECT_RETRY_MS
        while (isCurrent(gen)) {
            val now = System.currentTimeMillis()
            if (mins > 0 && now >= LiveState.autoStopAtMs) {
                LiveState.addLog("Auto-stop after ${mins}min disconnect")
                return false
            }
            if (now >= retryAt) return true // retry connection
            // if user picked an adapter meanwhile, retry connection sooner
            if (profile.adapterMac.isNotEmpty() && LiveState.status.contains("לא נבחר")) return true
            Thread.sleep(1000)
            updateNotification()
        }
        return false
    }

    /** Speed/rpm/engine values mean nothing when disconnected (v1.5.1):
     *  a stale 99°C must not show as live with the engine off. */
    private fun clearLiveOnlyValues() {
        LiveState.speedKmh = null; LiveState.rpm = null
        LiveState.coolantC = null; LiveState.coolantAtMs = 0L
        LiveState.voltage = null; LiveState.voltageAtMs = 0L
        LiveState.fuelRateLh = null; LiveState.mafGs = null
    }

    private fun markGood() { lastGoodResponseMs = System.currentTimeMillis() }

    /** Connect failures repeat every retry; log only kind changes. */
    private fun logConnectFail(kind: String) {
        if (kind == lastConnectFailKind) return
        lastConnectFailKind = kind
        LiveState.addLog("Connect failed: $kind")
    }

    /**
     * Summary log line, at most once a minute while tracking
     * (v1.6.4). Speed range accumulates between lines; the rest is
     * the current value. Missing values are omitted.
     */
    private fun maybeLogSummary() {
        val speed = LiveState.speedKmh
        if (speed != null) {
            summarySpeedMin = minOf(summarySpeedMin ?: speed, speed)
            summarySpeedMax = maxOf(summarySpeedMax ?: speed, speed)
        }
        val now = System.currentTimeMillis()
        if (lastSummaryMs == 0L) { lastSummaryMs = now; return }
        if (now - lastSummaryMs < 60_000L) return
        lastSummaryMs = now
        LogSummary.formatSummary(
            summarySpeedMin, summarySpeedMax,
            LiveState.fuelLiters, LiveState.fuelPct,
            LiveState.odometerKm, LiveState.voltage, LiveState.coolantC
        )?.let { LiveState.addLog(it) }
        summarySpeedMin = speed; summarySpeedMax = speed
    }

    /** Engine-off candidate lifecycle (v1.7.0, see EngineOffDetector). */
    private fun handleEngineOff(event: EngineOffDetector.Event) {
        when (event) {
            EngineOffDetector.Event.CANDIDATE -> {
                val since = engineOff.candidateSinceMs
                if (ParkingManager.startProvisional(this, since))
                    LiveState.addLog("Engine off at standstill — provisional parking capture")
                else
                    LiveState.addLog("Engine off at standstill — provisional capture not started")
            }
            EngineOffDetector.Event.CANCELLED -> {
                ParkingManager.cancelProvisional(this, "engine restarted or driving")
                LiveState.addLog("Engine-off candidate cancelled (start-stop / driving)")
            }
            EngineOffDetector.Event.CONFIRMED -> {
                if (ParkingManager.hasProvisional) {
                    ParkingManager.confirmProvisional(this)
                    parkingCapturedThisConnection = true
                    droveThisConnection = false
                    LiveState.addLog("Parking captured at engine-off (confirmed, engine stayed off)")
                } else {
                    // Provisional never started (no permission / auto
                    // off): leave disconnect/stop fallback in charge.
                    LiveState.addLog("Engine-off confirmed but no provisional capture to save")
                }
            }
            EngineOffDetector.Event.NONE -> {}
        }
    }

    private fun pollLoop(elm: Elm, supported: Set<Int>, gen: Int) {
        activeElm = elm
        var cycle = 0
        lastTickMs = System.currentTimeMillis()
        lastGoodResponseMs = System.currentTimeMillis()
        lastSummaryMs = 0L; summarySpeedMin = null; summarySpeedMax = null
        while (isCurrent(gen) && elm.disconnectedReason == null) {
            if (explorerHeld()) { // PID Explorer owns the adapter right now
                lastTickMs = System.currentTimeMillis()
                lastGoodResponseMs = System.currentTimeMillis() // freeze watchdog during hold
                Thread.sleep(300)
                continue
            }
            cycle++
            try {
                if (requestClearCodes) {
                    requestClearCodes = false
                    elm.cmd("04", 8000)
                    LiveState.addLog("DTC cleared by user")
                    Thread.sleep(500); refreshDtcs(elm)
                    setStatus("הקודים נמחקו")
                }
                if (requestDtcRefresh) { requestDtcRefresh = false; refreshDtcs(elm) }

                var cycleSpeed: Double? = null
                var cycleRpm: Double? = null
                if (0x0D in supported || supported.isEmpty()) elm.pid(0x0D)?.let {
                    if (it.isNotEmpty()) { cycleSpeed = it[0].toDouble(); LiveState.speedKmh = cycleSpeed; lastSpeedAtMs = System.currentTimeMillis(); if (it[0] > 10) { droveThisConnection = true; parkingCapturedThisConnection = false }; markGood() }
                }
                if (0x0C in supported) elm.pid(0x0C)?.let {
                    if (it.size >= 2) { cycleRpm = (it[0] * 256 + it[1]) / 4.0; LiveState.rpm = cycleRpm; markGood() }
                }
                if (!demoMode && !parkingCapturedThisConnection) {
                    handleEngineOff(engineOff.onReading(
                        cycleRpm, cycleSpeed, droveThisConnection,
                        System.currentTimeMillis()))
                }
                if (0x5E in supported) elm.pid(0x5E)?.let { if (it.size >= 2) { LiveState.fuelRateLh = (it[0] * 256 + it[1]) / 20.0; lastFuelRateAtMs = System.currentTimeMillis(); markGood() } }
                if (0x10 in supported) elm.pid(0x10)?.let { if (it.size >= 2) { LiveState.mafGs = (it[0] * 256 + it[1]) / 100.0; lastMafAtMs = System.currentTimeMillis(); markGood() } }

                // Charging voltage every cycle (v1.5.1): it was read
                // only every 5 cycles and its card text got truncated,
                // so Roman never saw it. Timestamped for freshness.
                if (0x42 in supported) elm.pid(0x42)?.let {
                    if (it.size >= 2) {
                        val v = (it[0] * 256 + it[1]) / 1000.0
                        if (v in 5.0..20.0) {
                            LiveState.voltage = v
                            LiveState.voltageAtMs = System.currentTimeMillis(); markGood()
                        }
                    }
                } else if (cycle % 5 == 1) parseVoltage(elm.cmd("ATRV"))?.let {
                    if (it in 5.0..20.0) {
                        LiveState.voltage = it
                        LiveState.voltageAtMs = System.currentTimeMillis()
                    }
                }
                if (cycle % 5 == 1) {
                    if (0x2F in supported) elm.pid(0x2F)?.let { if (it.isNotEmpty()) onFuelPct(it[0] * 100.0 / 255.0) }
                    if (0x05 in supported) elm.pid(0x05)?.let { if (it.isNotEmpty()) { LiveState.coolantC = it[0] - 40.0; LiveState.coolantAtMs = System.currentTimeMillis(); markGood() } }
                    else if (0x67 in supported) elm.pid(0x67)?.let { Elm.parseCoolant67(it)?.let { t -> LiveState.coolantC = t; LiveState.coolantAtMs = System.currentTimeMillis(); markGood() } }
                    if (0x31 in supported) elm.pid(0x31)?.let { if (it.size >= 2) { LiveState.distSinceClearKm = (it[0] * 256 + it[1]).toDouble(); markGood() } }
                    if (0x01 in supported) elm.pid(0x01)?.let { if (it.isNotEmpty()) { LiveState.milOn = (it[0] and 0x80) != 0; markGood() } }
                }
                if (cycle % 15 == 1) {
                    var gotOdo = false
                    if (0xA6 in supported) elm.pid(0xA6)?.let {
                        if (it.size >= 4) {
                            val km = ((it[0].toLong() shl 24) or (it[1].toLong() shl 16) or (it[2].toLong() shl 8) or it[3].toLong()) / 10.0
                            if (km in 0.0..2_000_000.0) { onOdometer(km, "OBD תקני"); gotOdo = true }
                        }
                    }
                    if (profile.hyundaiCluster) tryHyundaiCluster(elm, needOdo = !gotOdo)
                }
                integrate()
                // Driving again closes the active parking (v1.4).
                if (cycle % 10 == 5 && (LiveState.speedKmh ?: 0.0) > 10.0 &&
                    ParkingStore(this).active() != null) {
                    ParkingManager.endActive(this)
                    LiveState.addLog("Parking ended (driving)")
                }
                haMaybeSend()
                maybeLogSummary()
                if (cycle % 40 == 20) HaSender.flushPending(this)
                LiveState.lastUpdateMs = System.currentTimeMillis()
                if (cycle % 5 == 0) updateNotification()
            } catch (e: Exception) {
                LiveState.addLog("poll error: ${e.message}")
            }
            if (cycle % 10 == 3) try { pollCustomSensors(elm) } catch (e: Exception) {
                LiveState.addLog("custom sensor poll failed: ${e.javaClass.simpleName}")
            }
            // TPMS only while the status tab is on screen (v1.9.1):
            // calm rate, read-only, never in demo (no fake numbers).
            if (cycle % 10 == 7 && LiveState.statusTabVisible && !demoMode && !explorerHeld()) {
                try { pollTpms(elm) } catch (e: Exception) {
                    LiveState.addLog("TPMS poll failed: ${e.javaClass.simpleName}")
                }
                // Verified oil/climate for the car illustration (v1.10.0).
                try { pollStatusVerified(elm) } catch (e: Exception) {
                    LiveState.addLog("status verified poll failed: ${e.javaClass.simpleName}")
                }
                // Dashboard standard PIDs (v1.11.0).
                try { pollDashboard(elm, supported) } catch (e: Exception) {
                    LiveState.addLog("dashboard poll failed: ${e.javaClass.simpleName}")
                }
            }
            // Promoted gear/brake (v1.11.6): status tab only, every
            // other cycle (~1.4 s) so gear changes are visible.
            if (cycle % 2 == 0 && LiveState.statusTabVisible && !demoMode &&
                !explorerHeld()) try { pollGearBrake(elm) } catch (e: Exception) {
                LiveState.addLog("gear/brake poll failed: ${e.javaClass.simpleName}")
            }
            // Experimental candidates only while their collapsed
            // section is expanded (v1.10.1): eight per poll cycle
            // (~0.7 s), so one full round of all candidates
            // finishes in seconds, not over a minute.
            if (LiveState.experimentalVisible && !demoMode &&
                !explorerHeld()) try {
                pollStatusCandidates(elm, 8)
            } catch (e: Exception) {
                LiveState.addLog("status candidate poll failed: ${e.javaClass.simpleName}")
            }
            // Watchdog: socket open but the ECU stopped answering
            // (adapter wedged / car slept). Drop and reconnect instead
            // of showing frozen values forever.
            if (!explorerHeld() && System.currentTimeMillis() - lastGoodResponseMs > STALE_RESPONSE_MS) {
                LiveState.addLog("Watchdog: no ECU response for ${STALE_RESPONSE_MS / 1000}s — reconnecting")
                break
            }
            Thread.sleep(700)
        }
        if (activeElm === elm) activeElm = null
    }

    /**
     * Home Assistant, simple policy (v1.5.1): first send after connect,
     * then at most every 5 minutes and only when fuel/odometer changed
     * (HaLogic.decideSend); final send on disconnect/stop. Checked at
     * most every 30 s here so the store is not read every poll cycle.
     */
    private fun haMaybeSend() {
        val disp = UiLogic.displayFuel(LiveState.fuelLiters,
            profile.tankLiters, profile.sensorFullLiters) ?: return
        val nowMs = System.currentTimeMillis()
        if (haSentThisConnection && nowMs - lastHaCheckMs < 30_000L) return
        lastHaCheckMs = nowMs
        HaSender.maybeSend(this, disp.liters, disp.pct,
            LiveState.odometerKm, reason = HaLogic.Reason.PERIODIC,
            readingAtMs = LiveState.fuelAtMs)
        // Even if decideSend skipped an identical value, HA already
        // holds it — the first-send-on-connect is satisfied.
        haSentThisConnection = true
    }

    private fun pollCustomSensors(elm: Elm) {
        val sensors = try { store.customSensors() } catch (_: Exception) { return }
        if (sensors.isEmpty()) return
        val values = LiveState.customValues.toMutableMap()
        for (sensor in sensors) {
            if (explorerHeld()) break
            // Re-validate stored sensors every poll: a header/command
            // saved before validation existed (or pasted with a newline)
            // must never reach the adapter unchecked.
            val headerErr = PidSafety.checkHeader(sensor.header)
            val cmdErr = PidSafety.check(sensor.command)
            if (headerErr != null || cmdErr != null) {
                values[sensor.id.toString()] = "חיישן לא תקין — נחסם"
                continue
            }
            val header = sensor.header.uppercase().ifEmpty { "7DF" }
            try {
                if (header != "7DF") {
                    elm.cmd("ATSH$header")
                    val respId = header.toIntOrNull(16)?.plus(8)
                    if (respId != null) elm.cmd("ATCRA%03X".format(respId))
                }
                val resp = elm.cmd(sensor.command.uppercase(), 3000)
                val payload = PidUtil.payload(sensor.command, resp)
                values[sensor.id.toString()] = if (payload == null) "אין תשובה"
                else {
                    val v = Formula.eval(sensor.formula, payload)
                    if (v != null) "%.2f %s".format(java.util.Locale.US, v, sensor.unit).trim()
                    else PidUtil.hex(payload)
                }
            } catch (_: Exception) {
                // Restore happens in finally either way.
            } finally {
                // Always clear the receive filter / restore the header,
                // even when the sensor command threw (v1.6.5 cleanup;
                // the catch did this before, finally cannot be skipped).
                if (header != "7DF") {
                    try { elm.cmd("ATAR"); elm.cmd("ATSH7DF") } catch (_: Exception) {}
                }
            }
        }
        LiveState.customValues = values
    }

    /** TPMS 7A0 22C00B (v1.9.1, temporary wheel order — see Tpms.kt). */
    private fun pollTpms(elm: Elm) {
        var payload: List<Int>? = null
        try {
            elm.cmd("ATSH${Tpms.HEADER}"); elm.cmd("ATCRA7A8")
            payload = PidUtil.payload(Tpms.COMMAND, elm.cmd(Tpms.COMMAND, 4000))
        } catch (_: Exception) {
            payload = null
        } finally {
            try { elm.cmd("ATAR"); elm.cmd("ATSH7DF") } catch (_: Exception) {}
        }
        val wheels = payload?.let { Tpms.decode(it) }
        if (payload == null || wheels == null) {
            // Keep last known values; only the state line changes.
            LiveState.tpmsState = "no_response"
            if (payload != null) LiveState.tpmsRawHex = PidUtil.hex(payload)
            return
        }
        LiveState.tpmsRawHex = PidUtil.hex(payload)
        profile.lastTpmsRaw = LiveState.tpmsRawHex
        // Per-wheel sleeping (2026-12-29: 3 zero, RR live): keep
        // last-known for sleeping wheels, never show 0 PSI / -50 C.
        val merged = Tpms.mergeSleeping(wheels,
            LiveState.tpmsWheels ?: Tpms.decodeSaved(profile.lastTpms))
        LiveState.tpmsWheels = merged
        LiveState.tpmsAtMs = System.currentTimeMillis()
        LiveState.tpmsState = if (Tpms.anySleeping(merged)) "sleeping" else ""
        profile.lastTpms = Tpms.encode(merged)
        profile.lastTpmsAtMs = LiveState.tpmsAtMs
        markGood()
    }

    /** One read-only DID query with header/filter restore. */
    private fun queryDid(elm: Elm, header: String, command: String,
                         timeoutMs: Long = 4000): List<Int>? {
        var payload: List<Int>? = null
        try {
            elm.cmd("ATSH$header")
            val respId = header.toIntOrNull(16)?.plus(8)
            if (respId != null) elm.cmd("ATCRA%03X".format(respId))
            payload = PidUtil.payload(command, elm.cmd(command, timeoutMs))
        } catch (_: Exception) {
            payload = null
        } finally {
            try { elm.cmd("ATAR"); elm.cmd("ATSH7DF") } catch (_: Exception) {}
        }
        return payload
    }

    /** Verified oil + climate (v1.10.0), persisted as last-known. */
    private fun pollStatusVerified(elm: Elm) {
        var got = false
        queryDid(elm, StatusPids.OIL_HEADER, StatusPids.OIL_COMMAND)
            ?.let { StatusPids.oilTempC(it) }?.let { v ->
                if (v in -30.0..180.0) {
                    LiveState.oilTempC = v; profile.lastOilTempC = v; got = true
                }
            }
        queryDid(elm, StatusPids.CLIMATE_HEADER, StatusPids.CLIMATE_COMMAND)
            ?.also { payload ->
                StatusPids.evaporatorC(payload)?.let { ev ->
                    if (ev in -20.0..60.0) LiveState.evaporatorC = ev
                }
            }
            ?.let { StatusPids.climateC(it) }?.let { (inside, outside) ->
                if (inside in -30.0..70.0 && outside in -40.0..60.0) {
                    LiveState.insideTempC = inside; LiveState.outsideTempC = outside
                    profile.lastInsideTempC = inside; profile.lastOutsideTempC = outside
                    got = true
                }
            }
        if (got) {
            LiveState.statusVerifiedAtMs = System.currentTimeMillis()
            profile.lastStatusAtMs = LiveState.statusVerifiedAtMs
            markGood()
        }
    }

    /** Gear/clutch + brake switch (v1.11.6 promoted verified). */
    private fun pollGearBrake(elm: Elm) {
        queryDid(elm, "7E1", "2201A4", 1500)
            ?.let { StatusPids.gearClutch(it) }?.let { g ->
                LiveState.gearCurrent = g.current
                LiveState.gearTarget = g.target
                LiveState.clutch1C = g.clutch1C
                LiveState.clutch2C = g.clutch2C
                markGood()
            }
        queryDid(elm, "770", "22BC06", 1500)
            ?.let { StatusPids.brakePressed(it) }?.let {
                LiveState.brakePressed = it
            }
    }

    /**
     * Dashboard standard PIDs (v1.11.0), only while the status tab
     * is visible and only PIDs the car lists as supported (05/2F/
     * A6/10 are absent on Roman's Kona; 5C is not in its bitmap
     * either, so oil-std stays "—" and oil comes from 22E001).
     * Persisted as last-known for the disconnected dashboard.
     */
    private fun pollDashboard(elm: Elm, supported: Set<Int>) {
        fun pid(id: Int): List<Int>? =
            if (supported.isEmpty() || id in supported)
                elm.pid(id, 1500) else null
        var got = false
        pid(0x0F)?.firstOrNull()?.let {
            LiveState.intakeC = it - 40.0; got = true }
        pid(0x11)?.firstOrNull()?.let {
            LiveState.throttlePct = it * 100.0 / 255; got = true }
        pid(0x0B)?.firstOrNull()?.let {
            LiveState.mapKpa = it.toDouble(); got = true }
        pid(0x33)?.firstOrNull()?.let {
            LiveState.baroKpa = it.toDouble(); got = true }
        pid(0x46)?.firstOrNull()?.let {
            LiveState.ambientC = it - 40.0; got = true }
        pid(0x5C)?.firstOrNull()?.let {
            LiveState.oilStdC = it - 40.0; got = true }
        pid(0x04)?.firstOrNull()?.let {
            LiveState.engineLoadPct = it * 100.0 / 255; got = true }
        if (!got) return
        LiveState.dashboardAtMs = System.currentTimeMillis()
        val saved = mutableMapOf<String, Double>()
        LiveState.voltage?.let { saved["voltage"] = it }
        LiveState.coolantC?.let { saved["coolant"] = it }
        LiveState.intakeC?.let { saved["intake"] = it }
        LiveState.throttlePct?.let { saved["throttle"] = it }
        LiveState.mapKpa?.let { saved["map"] = it }
        LiveState.baroKpa?.let { saved["baro"] = it }
        LiveState.ambientC?.let { saved["ambient"] = it }
        LiveState.oilStdC?.let { saved["oilStd"] = it }
        LiveState.engineLoadPct?.let { saved["load"] = it }
        LiveState.gearCurrent?.let { saved["gear"] = it.toDouble() }
        LiveState.gearTarget?.let { saved["gearTarget"] = it.toDouble() }
        LiveState.clutch1C?.let { saved["clutch1"] = it }
        LiveState.clutch2C?.let { saved["clutch2"] = it }
        LiveState.brakePressed?.let { saved["brake"] = if (it) 1.0 else 0.0 }
        LiveState.evaporatorC?.let { saved["evaporator"] = it }
        profile.lastDashboard = saved.entries.joinToString(";") {
            "${it.key}=${"%.2f".format(java.util.Locale.US, it.value)}" }
        profile.lastDashboardAtMs = LiveState.dashboardAtMs
        markGood()
    }

    private var statusCandidateIdx = 0


    /**
     * Experimental candidates, [count] per poll cycle (v1.10.1).
     * Consecutive candidates sharing a header reuse one
     * ATSH/ATCRA setup. Standard PIDs (header 7DF) go through
     * Elm.pid — the same functional route the dashboard uses for
     * 015E/0167. The old path set ATCRA7E7 (7DF+8), filtering out
     * the ECU's 7E8 reply, so every standard PID looked like
     * "no response". Short timeout: a silent module must not stall
     * the round.
     */
    private fun pollStatusCandidates(elm: Elm, count: Int) {
        val values = LiveState.statusValues.toMutableMap()
        var currentHeader: String? = null
        try {
            repeat(count) {
                val cand = StatusPids.experimental[
                    statusCandidateIdx % StatusPids.experimental.size]
                statusCandidateIdx++
                val payload: List<Int>? = try {
                    if (cand.header == "7DF") {
                        if (currentHeader != null) {
                            elm.cmd("ATAR"); elm.cmd("ATSH7DF")
                            currentHeader = null
                        }
                        // Bitmaps are queried raw below (both ECUs).
                        if (cand.command in BITMAP_COMMANDS) null
                        else cand.command.removePrefix("01")
                            .toIntOrNull(16)?.let { elm.pid(it, 1200) }
                    } else {
                        if (currentHeader != cand.header) {
                            elm.cmd("ATSH${cand.header}")
                            cand.header.toIntOrNull(16)?.plus(8)?.let {
                                elm.cmd("ATCRA%03X".format(it)) }
                            currentHeader = cand.header
                        }
                        PidUtil.payload(cand.command,
                            elm.cmd(cand.command, 1200))
                    }
                } catch (_: Exception) { null }
                // Bitmap candidates (v1.11.6): engine+TCM both
                // answer; first-reply truncation showed whichever
                // ECU answered first. Re-query raw and label both.
                val bitmap = if (cand.header == "7DF" &&
                    cand.command in BITMAP_COMMANDS) try {
                    val base = cand.command.removePrefix("01")
                        .toInt(16)
                    StatusPids.bitmapDisplay(base, Elm.parsePidResponses(
                        elm.cmd(cand.command, 1500), base))
                } catch (_: Exception) { null } else null
                values[cand.label] = when {
                    bitmap != null ->
                        "${bitmap.first} · ${PidUtil.hex(bitmap.second)}"
                    payload == null -> "אין תשובה"
                    else -> {
                        val decoded = cand.decode(payload)
                        val hex = PidUtil.hex(payload.take(24)) +
                            if (payload.size > 24) " …" else ""
                        if (decoded != null) "$decoded · $hex" else hex
                    }
                }
            }
        } finally {
            if (currentHeader != null) try {
                elm.cmd("ATAR"); elm.cmd("ATSH7DF")
            } catch (_: Exception) {}
        }
        LiveState.statusValues = values
        LiveState.statusValuesAtMs = System.currentTimeMillis()
        // Persist last raw values so experimental also shows last-known
        // and share is never empty before a scan (v1.10.1).
        profile.lastExperimental = values.entries.joinToString("\n") {
            "${it.key}\u0001${it.value}" }
        profile.lastExperimentalAtMs = System.currentTimeMillis()
    }

    private fun tryHyundaiCluster(elm: Elm, needOdo: Boolean) {
        var data: List<Int>? = null
        try {
            elm.cmd("ATSH7C6"); elm.cmd("ATCRA7CE")
            val resp = elm.cmd("22B002", 6000)
            data = Elm.parseCluster(resp)
        } catch (_: Exception) {
            data = null
        } finally {
            // ATAR clears the receive filter; bare ATCRA is rejected by
            // ELM327 ("?") and left standard PIDs blocked (v1.1 bug).
            // finally (v1.6.5 cleanup): restore even when 22B002 threw.
            try { elm.cmd("ATAR"); elm.cmd("ATSH7DF") } catch (_: Exception) {}
        }
        run {
            val clusterData = data ?: return
            val data = clusterData
            val values = Elm.clusterValues(data, profile.tankLiters)
            // Cluster fuel validity transitions only (v1.6.4): the
            // fuel byte reads 0xFF with the car off; logging every
            // such read flooded the old log.
            val fuelValid = values.fuelLiters != null
            if (clusterFuelValid != fuelValid) {
                if (clusterFuelValid != null || !fuelValid) {
                    LiveState.addLog(if (fuelValid)
                        "Cluster fuel valid again: ${"%.1f".format(values.fuelLiters)}L"
                    else "Cluster fuel invalid (car off?) — odometer may still update")
                }
                clusterFuelValid = fuelValid
            }
            // Odometer first, so a refuel record created by the fuel
            // check below uses the fresh value, not a stale one.
            if (needOdo) values.odometerKm?.let { onOdometer(it, "לוח שעונים יונדאי/קיה") }
            values.fuelLiters?.let { fuelL ->
                markGood(); lastClusterFuelAtMs = System.currentTimeMillis()
                // Percent follows the liters on every cluster read
                // (v1.2 froze it at the first read). The existing
                // refuel check/baseline runs only on the first fuel
                // reading of the session; later reads leave the
                // baseline alone (cluster noise ~±2 L while driving).
                // If PID 012F already consumed the first-read flag on
                // other cars, this is a display-only update. Display
                // liters/percent are smoothed (v1.3.2); the raw value
                // is kept for the baseline and diagnostics.
                val update = Elm.clusterFuelUpdate(fuelL, profile.sensorFullLiters, firstFuelThisSession)
                onFuelReading(fuelL, update.pct, updateBaseline = update.runRefuelCheck)
            }
        }
    }

    private fun refreshDtcs(elm: Elm) {
        try {
            // null = not read (NO DATA/timeout): keep the previous
            // list instead of showing "no codes" on a comm failure.
            elm.dtcs(0x03)?.let { LiveState.storedDtcs = it }
            elm.dtcs(0x07)?.let { LiveState.pendingDtcs = it }
            elm.dtcs(0x0A)?.let { LiveState.permanentDtcs = it }
            LiveState.addLog("DTC stored=${LiveState.storedDtcs} pending=${LiveState.pendingDtcs} perm=${LiveState.permanentDtcs}")
        } catch (e: Exception) { LiveState.addLog("dtc error ${e.message}") }
    }

    private fun parseVoltage(resp: String): Double? =
        Regex("""(\d+\.\d+)\s*V""").find(resp)?.groupValues?.get(1)?.toDoubleOrNull()

    // ---------------- tracking math ----------------
    private fun onFuelPct(pct: Double) {
        // One fuel source at a time: when the Hyundai cluster is
        // answering, standard PID 012F must not fight it in the smoother.
        if (System.currentTimeMillis() - lastClusterFuelAtMs < 60_000L) return
        onFuelReading(pct / 100.0 * profile.sensorFullLiters, pct,
            updateBaseline = firstFuelThisSession)
    }

    /**
     * One raw fuel reading. Display liters/percent come from the
     * smoother (median + state-dependent EMA, see FuelSmoother) so
     * they move together without jumping in drive; the raw value is
     * kept in LiveState.fuelLitersRaw. The between-session refuel
     * check and the stored baseline always use the RAW percent, and
     * only when [updateBaseline] — cluster reads after the first one
     * must not move the baseline (noise ~±2 L while driving).
     */
    private fun onFuelReading(rawLiters: Double, rawPct: Double, updateBaseline: Boolean) {
        fuelReadThisSession = true
        LiveState.fuelLitersRaw = rawLiters
        val smoothed = fuelSmoother.onReading(rawLiters, LiveState.speedKmh)
        LiveState.fuelLiters = smoothed
        LiveState.fuelAtMs = System.currentTimeMillis()
        LiveState.fuelPct = UiLogic.displayFuel(smoothed, profile.tankLiters,
            profile.sensorFullLiters)?.pct
        if (!demoMode) {
            profile.lastFuelLiters = smoothed
            profile.lastKnownAtMs = System.currentTimeMillis()
        }
        if (!demoMode) {
            // Smart refuel detection (v1.5) replaces the old basic
            // 8% first-read check: stable parked step, anytime.
            RefuelManager.onFuelReading(this, rawLiters, LiveState.speedKmh,
                LiveState.odometerKm)
            if (updateBaseline) {
                firstFuelThisSession = false
                profile.lastFuelPct = rawPct
            }
        }
    }

    private fun onOdometer(km: Double, source: String) {
        LiveState.odometerKm = km; LiveState.odometerSource = source
        if (demoMode) { lastOdoKm = km; return } // demo never writes real counters/profile
        val prev = lastOdoKm ?: profile.lastOdometerKm.takeIf { it > 0 }
        if (prev != null) {
            val delta = km - prev
            if (delta in 0.0..50.0 && delta > 0) addDistance(delta)
        }
        lastOdoKm = km; lastOdoAtMs = System.currentTimeMillis(); profile.lastOdometerKm = km
        profile.lastKnownAtMs = System.currentTimeMillis()
    }

    private fun addDistance(km: Double) {
        if (demoMode) { LiveState.sessionKm += km; return }
        profile.distSinceRefuelKm += km
        profile.totalTrackedKm += km
        LiveState.sessionKm += km
        if (profile.odometerBaselineKm > 0 && LiveState.odometerKm == null) {
            LiveState.odometerKm = profile.odometerBaselineKm + profile.totalTrackedKm
            LiveState.odometerSource = "בסיס ידני + מרחק נמדד"
        }
    }

    private fun integrate() {
        val now = System.currentTimeMillis()
        val dtH = (now - lastTickMs) / 3_600_000.0
        lastTickMs = now
        if (dtH <= 0 || dtH > 0.05) { lastSpeedKmh = LiveState.speedKmh; return }
        // Only integrate fresh values: a PID that stopped answering must
        // not keep accumulating distance/fuel from its last reading.
        val speedFresh = demoMode || now - lastSpeedAtMs < 30_000L
        val speed = if (speedFresh) LiveState.speedKmh else null
        if (speed != null && lastSpeedKmh != null &&
            (lastOdoKm == null || now - lastOdoAtMs > 60_000L)) {
            addDistance((speed + lastSpeedKmh!!) / 2.0 * dtH)
        }
        lastSpeedKmh = speed
        var rateLh = if (demoMode || now - lastFuelRateAtMs < 30_000L) LiveState.fuelRateLh else null
        if (rateLh == null || rateLh <= 0) {
            val maf = if (demoMode || now - lastMafAtMs < 30_000L) LiveState.mafGs else null
            maf?.let {
                if (it > 0) {
                    val afr = if (profile.fuelType == "diesel") 14.5 else 14.7
                    val density = if (profile.fuelType == "diesel") 0.835 else 0.745 // kg/L
                    rateLh = it / afr * 3.6 / density // g/s -> L/h
                }
            }
        }
        rateLh?.let {
            if (it in 0.0..80.0) {
                // Session fuel only (v1.6): the since-refuel
                // integration and its calibration were deleted.
                LiveState.sessionFuelL += it * dtH
            }
        }
    }

    // ---------------- demo ----------------
    private fun demoLoop(gen: Int) {
        LiveState.connected = true; LiveState.adapterLabel = "מצב הדגמה"
        LiveState.supportedPids = setOf(0x05, 0x0C, 0x0D, 0x10, 0x2F, 0x42, 0x5E, 0xA6, 0x31, 0x01)
        LiveState.storedDtcs = listOf("P0420"); LiveState.pendingDtcs = emptyList(); LiveState.permanentDtcs = emptyList()
        LiveState.milOn = true
        var fuel = 62.0; var odo = 84512.0; var t = 0.0
        lastTickMs = System.currentTimeMillis()
        lastSummaryMs = 0L; summarySpeedMin = null; summarySpeedMax = null
        setStatus("מצב הדגמה — נתונים מדומים")
        // Demo must not touch the real refuel baseline or counters.
        onFuelReading(fuel / 100.0 * profile.sensorFullLiters, fuel, updateBaseline = false)
        while (isCurrent(gen)) {
            t += 1
            val speed = maxOf(0.0, 55 + 45 * kotlin.math.sin(t / 9.0))
            LiveState.speedKmh = speed
            LiveState.rpm = 900 + speed * 32
            LiveState.coolantC = minOf(92.0, 55 + t * 0.7); LiveState.coolantAtMs = System.currentTimeMillis()
            LiveState.voltage = 14.1; LiveState.voltageAtMs = System.currentTimeMillis()
            LiveState.fuelRateLh = 0.7 + speed * 0.075
            LiveState.mafGs = LiveState.fuelRateLh!! * 3.4
            odo += speed / 3600.0
            onOdometer(odo, "הדגמה")
            fuel = maxOf(5.0, fuel - LiveState.fuelRateLh!! / 3600.0 / profile.tankLiters * 100)
            onFuelReading(fuel / 100.0 * profile.sensorFullLiters, fuel, updateBaseline = false)
            integrate()
            try {
                val sensors = store.customSensors()
                if (sensors.isNotEmpty()) LiveState.customValues = sensors.associate { sensor ->
                    sensor.id.toString() to if (sensor.name.contains("דלת"))
                        (if (DemoElm.doorOpen) "פתוחה (הדגמה)" else "סגורה (הדגמה)")
                    else "%.1f %s (הדגמה)".format(java.util.Locale.US, 50 + 10 * kotlin.math.sin(t / 7.0), sensor.unit)
                }
            } catch (_: Exception) {}
            maybeLogSummary()
            LiveState.lastUpdateMs = System.currentTimeMillis()
            updateNotification()
            Thread.sleep(1000)
        }
        if (isCurrent(gen)) shutdown()
    }

    // ---------------- notification ----------------
    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("obd", "מעקב OBD", NotificationManager.IMPORTANCE_LOW).apply {
            description = "מצב חיבור ונתוני רכב בזמן מעקב"
        })
    }
    private fun setStatus(s: String) { LiveState.status = s; updateNotification() }
    private fun updateNotification() {
        if (!running) return
        val n = buildNotification(LiveState.status)
        val text = n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        if (text == lastNotificationText) return // don't re-post identical notifications every second
        lastNotificationText = text
        val nm = getSystemService(NotificationManager::class.java)
        try { nm.notify(1, n) } catch (_: Exception) {}
    }
    private fun buildNotification(status: String): Notification {
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, ObdService::class.java).setAction(ACTION_STOP)
                .putExtra(EXTRA_STOP_REASON, "user"), PendingIntent.FLAG_IMMUTABLE)
        val fuel = LiveState.fuelPct?.let { "דלק ${"%.0f".format(it)}%" } ?: ""
        val lastRefuel = try { store.refuels(1).firstOrNull() } catch (_: Exception) { null }
        val sinceKm = RefuelLogic.kmSinceRefuel(LiveState.odometerKm,
            lastRefuel?.odometerKm, profile.distSinceRefuelKm)
        val since = if (lastRefuel != null) "מאז תדלוק ${"%.0f".format(sinceKm)} ק״מ" else ""
        val cons = consumptionText()
        val countdown = if (LiveState.autoStopAtMs > 0) {
            val remainMin = maxOf(0, (LiveState.autoStopAtMs - System.currentTimeMillis()) / 60000)
            " · ייסגר בעוד כ־$remainMin דק׳"
        } else ""
        val text = listOf(status, fuel, since, cons).filter { it.isNotEmpty() }.joinToString(" · ") + countdown
        return NotificationCompat.Builder(this, "obd")
            .setSmallIcon(R.drawable.ic_shortcut)
            .setContentTitle(if (LiveState.demo) "OBD לרכב — הדגמה" else "OBD לרכב")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, "עצור מעקב", stop)
            .addAction(0, "חניתי פה", PendingIntent.getBroadcast(this, 2,
                Intent(this, ParkingReceiver::class.java)
                    .setAction(ParkingManager.ACTION_MANUAL),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            .build()
    }
    private fun consumptionText(): String {
        val refs = try { store.refuels(2) } catch (_: Exception) { emptyList() }
        val segKm = if (refs.size == 2)
            RefuelLogic.segmentKm(refs[0].odometerKm, refs[1].odometerKm) else null
        val l100 = UiLogic.consumptionL100(refs.firstOrNull()?.liters, segKm) ?: return ""
        return "${"%.1f".format(l100)} ל׳/100ק״מ"
    }
}
