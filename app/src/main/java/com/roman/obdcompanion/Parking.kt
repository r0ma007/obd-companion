package com.roman.obdcompanion

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Parking tab (v1.4, see PARKING-PLAN.md). Location is captured only
 * at the moment parking starts — adapter disconnect / manual stop /
 * "חניתי פה" button — never sampled during a drive. Records live only
 * on the phone: not in the diagnostics log, not sent to Home Assistant.
 */

enum class PaidState { FREE, PAID, UNKNOWN }

data class ParkingRecord(
    val id: Long,
    var startedAtMs: Long,
    var endedAtMs: Long? = null,
    var lat: Double? = null,
    var lon: Double? = null,
    var accuracyM: Float? = null,
    var address: String? = null,
    val source: String = "auto", // auto | manual
    var paid: PaidState = PaidState.UNKNOWN,
    var hourlyRate: Double? = null,
    var reminderAtMs: Long? = null
) {
    val active get() = endedAtMs == null
    fun elapsedMs(nowMs: Long) = maxOf(0L, (endedAtMs ?: nowMs) - startedAtMs)
}

data class Fix(val lat: Double, val lon: Double, val accuracyM: Float, val atMs: Long)

/** Pure logic, unit-tested in ParkingTest. */
object ParkingLogic {
    const val GOOD_ACCURACY_M = 20f
    const val SEARCH_WINDOW_MS = 120_000L
    const val MANUAL_WINDOW_MS = 30_000L
    const val DEDUPE_RADIUS_M = 100.0
    const val DEDUPE_WINDOW_MS = 30 * 60_000L
    const val MAX_HISTORY = 50

    fun haversineM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * r * atan2(sqrt(a), sqrt(1 - a))
    }

    /** Initial bearing from point 1 to point 2, degrees 0..360 (0 = north). */
    fun bearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLon = Math.toRadians(lon2 - lon1)
        val y = sin(dLon) * cos(Math.toRadians(lat2))
        val x = cos(Math.toRadians(lat1)) * sin(Math.toRadians(lat2)) -
            sin(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * cos(dLon)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    /** Arrow rotation on screen: bearing to target minus device heading. */
    fun arrowRotationDeg(bearing: Double, heading: Double): Float =
        (((bearing - heading) % 360.0 + 360.0) % 360.0).toFloat()

    fun compassText(bearing: Double): String {
        val dirs = listOf("צפון", "צפון־מזרח", "מזרח", "דרום־מזרח",
            "דרום", "דרום־מערב", "מערב", "צפון־מערב")
        return dirs[(((bearing + 22.5) % 360.0) / 45.0).toInt() % 8]
    }

    fun formatElapsed(ms: Long): String {
        val totalSec = ms / 1000
        val h = totalSec / 3600; val m = (totalSec % 3600) / 60; val s = totalSec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    /**
     * "חנית לפני …" for the parking tab (v1.6.5, Roman: no need to say
     * there is no active paid parking — just show time since the last
     * parking). Minutes under an hour, H:MM hours up to a day, then days.
     */
    fun formatSinceParked(elapsedMs: Long): String {
        val totalMin = maxOf(0L, elapsedMs) / 60_000L
        return when {
            totalMin < 1 -> "חנית עכשיו"
            totalMin == 1L -> "חנית לפני דקה"
            totalMin < 60 -> "חנית לפני $totalMin דקות"
            totalMin < 24 * 60 -> "חנית לפני %d:%02d שעות".format(totalMin / 60, totalMin % 60)
            totalMin < 48 * 60 -> "חנית לפני יום"
            else -> "חנית לפני ${totalMin / (24 * 60)} ימים"
        }
    }

    /**
     * v1.6.5: when a capture search starts inside service shutdown,
     * the foreground service must stay alive until the search ends —
     * without ACCESS_BACKGROUND_LOCATION, Android 11+ starves GPS
     * samples to a background app once the FGS is gone. Only a search
     * that is actually running defers the final stop; a skipped or
     * instantly-finished capture never does.
     */
    fun deferShutdownForCapture(captureSearching: Boolean): Boolean = captureSearching

    /** Hard cap for the deferred stop: search window + margin. */
    const val CAPTURE_DEFER_TIMEOUT_MS = SEARCH_WINDOW_MS + 15_000L

    fun formatDistance(m: Double): String =
        if (m < 1000) "כ־${m.toInt()} מ׳" else "כ־%.1f ק״מ".format(Locale.US, m / 1000.0)

    /** Cost estimate from elapsed time and hourly tariff; null without tariff. */
    fun costEstimate(elapsedMs: Long, hourlyRate: Double?): Double? {
        if (hourlyRate == null || hourlyRate <= 0) return null
        return elapsedMs / 3_600_000.0 * hourlyRate
    }

    /**
     * Pick the fix to keep during the search window. A good early fix
     * is never replaced by a later one far away (the user may already
     * be walking away from the car); while accuracy is poor, a better
     * fix wins.
     */
    fun betterFix(current: Fix?, candidate: Fix): Fix {
        if (current == null) return candidate
        if (current.accuracyM <= GOOD_ACCURACY_M) {
            val moved = haversineM(current.lat, current.lon, candidate.lat, candidate.lon)
            return if (moved <= 50.0 && candidate.accuracyM < current.accuracyM) candidate else current
        }
        return if (candidate.accuracyM < current.accuracyM) candidate else current
    }

    enum class CaptureDecision { CAPTURE, PENDING, NONE }

    /**
     * Disconnect-after-drive decision (v1.6.3). The old gate required a
     * speed reading fresher than 60 s: at home the car sleeps, the ECU
     * stops answering, the 90 s watchdog ends polling with a stale
     * speed, and no parking was ever captured. A stale speed after a
     * drive means the car went to sleep parked — capture. Only a
     * FRESH speed above standstill defers to PENDING (mid-drive BT
     * drop); reconnect clears it, auto-stop captures from disconnect.
     */
    fun captureDecision(droveThisConnection: Boolean, freshSpeed: Boolean,
                        speedKmh: Double?): CaptureDecision = when {
        !droveThisConnection -> CaptureDecision.NONE
        // Last known speed above standstill (fresh or stale): defer;
        // reconnect clears, auto-stop captures from disconnect time.
        (speedKmh ?: 0.0) > 10.0 -> CaptureDecision.PENDING
        else -> CaptureDecision.CAPTURE
    }

    /** Same parking event reported twice (disconnect + stop, auto + manual). */
    fun isDuplicate(active: ParkingRecord?, lat: Double?, lon: Double?, startedAtMs: Long): Boolean {
        if (active == null || !active.active) return false
        if (kotlin.math.abs(startedAtMs - active.startedAtMs) > DEDUPE_WINDOW_MS) return false
        if (lat == null || lon == null || active.lat == null || active.lon == null) return true
        return haversineM(active.lat!!, active.lon!!, lat, lon) <= DEDUPE_RADIUS_M
    }
}

/** Local-only parking storage (SharedPreferences + JSON). */
class ParkingStore(ctx: Context) {
    private val p = ctx.getSharedPreferences("parking", Context.MODE_PRIVATE)
    companion object { val LOCK = Object() } // one lock for all instances (review 1.5)

    var autoEnabled: Boolean
        get() = p.getBoolean("autoEnabled", true)
        set(v) = p.edit().putBoolean("autoEnabled", v).apply()
    var locationPromptShown: Boolean
        get() = p.getBoolean("locationPromptShown", false)
        set(v) = p.edit().putBoolean("locationPromptShown", v).apply()
    var lastTariff: Double?
        get() = p.getFloat("lastTariff", Float.NaN).toDouble().takeIf { it.isFinite() && it > 0 }
        set(v) = p.edit().apply { if (v == null) remove("lastTariff") else putFloat("lastTariff", v.toFloat()) }.apply()

    fun all(): List<ParkingRecord> = synchronized(LOCK) { allLocked() }
    private fun allLocked(): List<ParkingRecord> {
        val raw = p.getString("records", null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { fromJson(arr.getJSONObject(it)) }
                .sortedByDescending { it.startedAtMs }
        } catch (_: Exception) { emptyList() }
    }

    fun active(): ParkingRecord? = all().firstOrNull { it.active }

    fun save(record: ParkingRecord) = synchronized(LOCK) {
        val list = allLocked().filter { it.id != record.id }.toMutableList()
        list += record
        persist(list)
    }

    fun delete(id: Long) = synchronized(LOCK) { persist(allLocked().filter { it.id != id }) }
    fun deleteAll() = synchronized(LOCK) { persist(emptyList()) }

    private fun persist(list: List<ParkingRecord>) {
        val sorted = list.sortedByDescending { it.startedAtMs }
        // Keep the active record plus the most recent history.
        val kept = sorted.filter { it.active } +
            sorted.filter { !it.active }.take(ParkingLogic.MAX_HISTORY)
        val arr = JSONArray()
        kept.forEach { arr.put(toJson(it)) }
        p.edit().putString("records", arr.toString()).commit() // survive process death right after parking
    }

    private fun toJson(r: ParkingRecord) = JSONObject().apply {
        put("id", r.id); put("startedAtMs", r.startedAtMs)
        r.endedAtMs?.let { put("endedAtMs", it) }
        r.lat?.let { put("lat", it) }; r.lon?.let { put("lon", it) }
        r.accuracyM?.let { put("accuracyM", it.toDouble()) }
        r.address?.let { put("address", it) }
        put("source", r.source); put("paid", r.paid.name)
        r.hourlyRate?.let { put("hourlyRate", it) }
        r.reminderAtMs?.let { put("reminderAtMs", it) }
    }

    private fun fromJson(o: JSONObject) = ParkingRecord(
        id = o.optLong("id"),
        startedAtMs = o.optLong("startedAtMs"),
        endedAtMs = if (o.has("endedAtMs")) o.optLong("endedAtMs") else null,
        lat = if (o.has("lat")) o.optDouble("lat") else null,
        lon = if (o.has("lon")) o.optDouble("lon") else null,
        accuracyM = if (o.has("accuracyM")) o.optDouble("accuracyM").toFloat() else null,
        address = o.optString("address").ifEmpty { null },
        source = o.optString("source", "auto"),
        paid = try { PaidState.valueOf(o.optString("paid", "UNKNOWN")) } catch (_: Exception) { PaidState.UNKNOWN },
        hourlyRate = if (o.has("hourlyRate")) o.optDouble("hourlyRate") else null,
        reminderAtMs = if (o.has("reminderAtMs")) o.optLong("reminderAtMs") else null
    )
}

object ParkingManager {
    const val NOTIF_PAID = 2
    const val NOTIF_SEARCH = 3
    const val NOTIF_REMINDER = 4
    const val ACTION_END = "com.roman.obdcompanion.PARKING_END"
    const val ACTION_EXTEND = "com.roman.obdcompanion.PARKING_EXTEND"
    const val ACTION_REMINDER = "com.roman.obdcompanion.PARKING_REMINDER"
    const val ACTION_MANUAL = "com.roman.obdcompanion.PARKING_MANUAL"
    @Volatile var searching = false
        private set
    private val captureLock = Object()
    private val pendingCallbacks = mutableListOf<(ParkingRecord) -> Unit>()

    fun hasLocationPermission(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Capture parking location in a search window (auto: up to 2 min,
     * manual: up to 30 s), stopping early on a good fix. [startedAtMs]
     * is the disconnect/press time — the timer never loses search time.
     * Callback (main thread) gets the saved record.
     *
     * Returns true when a location search is running (started here or
     * merged into one already running) and [onDone] will fire at its
     * finish; false when the capture was skipped or finished at once
     * (v1.6.5 — service shutdown uses this to decide whether to stay
     * in the foreground until the search ends).
     */
    fun capture(ctx: Context, source: String, startedAtMs: Long,
                onDone: ((ParkingRecord) -> Unit)? = null): Boolean {
        val appCtx = ctx.applicationContext
        val store = ParkingStore(appCtx)
        if (source == "auto" && !store.autoEnabled) {
            AppLog.log("Parking capture skipped: auto capture disabled in settings"); return false
        }
        if (!hasLocationPermission(appCtx)) {
            // Time-only record: the timer still works, location can be
            // added later with the manual button. Never invent a place.
            val rec = saveRecord(appCtx, source, startedAtMs, null)
            AppLog.log("Parking record saved (time only, no location permission)")
            onDone?.let { Handler(Looper.getMainLooper()).post { it(rec) } }
            return false
        }
        synchronized(captureLock) {
            if (searching) {
                // Manual during auto search: attach, never silently drop.
                AppLog.log("Parking capture merged into running location search (source=$source)")
                onDone?.let { pendingCallbacks += it }
                return true
            }
            searching = true
        }
        // Persist a time-only record NOW (review 1.5): if the process
        // dies during the search, only the location is lost, not the
        // parking/timer. The fix updates this record in finish().
        val initial = saveRecord(appCtx, source, startedAtMs, null)
        AppLog.log("Parking record saved, searching location (source=$source)")
        notifySearching(appCtx, true)
        val windowMs = if (source == "manual") ParkingLogic.MANUAL_WINDOW_MS
                       else ParkingLogic.SEARCH_WINDOW_MS
        val thread = HandlerThread("parking-location").apply { start() }
        val handler = Handler(thread.looper)
        val lm = appCtx.getSystemService(LocationManager::class.java)
        var best: Fix? = null
        var finished = false
        lateinit var listener: LocationListener
        fun finish() {
            if (finished) return
            finished = true
            try { lm.removeUpdates(listener) } catch (_: Exception) {}
            thread.quitSafely()
            val callbacks: List<(ParkingRecord) -> Unit>
            synchronized(captureLock) {
                searching = false
                callbacks = pendingCallbacks.toList(); pendingCallbacks.clear()
            }
            notifySearching(appCtx, false)
            val fix = best ?: lastKnownRecent(appCtx)
            // Update ONLY the record created at capture start: if the
            // user ended/deleted it or drove off during the search,
            // never resurrect an active parking (review 1.6.3).
            val existing = ParkingStore(appCtx).all().firstOrNull { it.id == initial.id }
            val rec = when {
                existing == null -> initial // deleted meanwhile: stay deleted
                fix == null -> existing
                else -> {
                    if (existing.lat == null ||
                        (existing.accuracyM ?: 999f) > ParkingLogic.GOOD_ACCURACY_M) {
                        existing.lat = fix.lat; existing.lon = fix.lon
                        existing.accuracyM = fix.accuracyM; existing.address = null
                        ParkingStore(appCtx).save(existing)
                    }
                    existing
                }
            }
            if (fix != null && existing != null && rec.address == null) geocodeAsync(appCtx, rec)
            Handler(Looper.getMainLooper()).post {
                onDone?.invoke(rec); callbacks.forEach { it(rec) }
            }
        }
        listener = object : LocationListener {
            override fun onLocationChanged(loc: Location) {
                if (loc.time < startedAtMs - 30_000L) return // cached old fix
                val cand = Fix(loc.latitude, loc.longitude,
                    if (loc.hasAccuracy()) loc.accuracy else 999f, loc.time)
                best = ParkingLogic.betterFix(best, cand)
                if (best!!.accuracyM <= ParkingLogic.GOOD_ACCURACY_M) handler.post { finish() }
            }
            @Deprecated("deprecated in API 29") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
            override fun onProviderEnabled(p: String) {}
            override fun onProviderDisabled(p: String) {}
        }
        handler.post {
            var requested = false
            for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                try {
                    if (lm.isProviderEnabled(provider)) {
                        lm.requestLocationUpdates(provider, 1000L, 0f, listener, thread.looper)
                        requested = true
                    }
                } catch (_: Exception) {}
            }
            if (!requested) finish()
            else handler.postDelayed({ finish() }, windowMs)
        }
        return true
    }

    private fun lastKnownRecent(ctx: Context): Fix? {
        if (!hasLocationPermission(ctx)) return null
        val lm = ctx.getSystemService(LocationManager::class.java)
        var best: Fix? = null
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER)) {
            try {
                val loc = lm.getLastKnownLocation(provider) ?: continue
                if (System.currentTimeMillis() - loc.time > 2 * 60_000L) continue
                val fix = Fix(loc.latitude, loc.longitude,
                    if (loc.hasAccuracy()) loc.accuracy else 999f, loc.time)
                best = ParkingLogic.betterFix(best, fix)
            } catch (_: Exception) {}
        }
        return best
    }

    /** Create or merge the active record; a new parking closes the old. */
    @Synchronized
    fun saveRecord(ctx: Context, source: String, startedAtMs: Long, fix: Fix?): ParkingRecord {
        val store = ParkingStore(ctx)
        val active = store.active()
        if (ParkingLogic.isDuplicate(active, fix?.lat, fix?.lon, startedAtMs) &&
            !(source == "manual" && fix == null && active?.lat == null &&
              startedAtMs - (active?.startedAtMs ?: 0) > 60_000L)) {
            val rec = active!!
            // Manual capture may refine a poor auto fix.
            if (fix != null && (rec.lat == null ||
                    (rec.accuracyM ?: 999f) > ParkingLogic.GOOD_ACCURACY_M)) {
                rec.lat = fix.lat; rec.lon = fix.lon; rec.accuracyM = fix.accuracyM
                rec.address = null
                store.save(rec)
                geocodeAsync(ctx, rec)
            }
            AppLog.log("Parking capture deduplicated into active record")
            updatePaidNotification(ctx)
            return rec
        }
        active?.let {
            it.endedAtMs = startedAtMs; it.reminderAtMs = null; store.save(it)
            cancelReminder(ctx) // old alarm must not fire for the new parking
        }
        val rec = ParkingRecord(
            id = startedAtMs, startedAtMs = startedAtMs,
            lat = fix?.lat, lon = fix?.lon, accuracyM = fix?.accuracyM,
            source = source)
        store.save(rec)
        updatePaidNotification(ctx)
        return rec
    }

    fun endActive(ctx: Context, atMs: Long = System.currentTimeMillis()): ParkingRecord? {
        val store = ParkingStore(ctx)
        val active = store.active() ?: return null
        active.endedAtMs = atMs
        active.reminderAtMs = null
        store.save(active)
        cancelReminder(ctx)
        updatePaidNotification(ctx)
        return active
    }

    fun setReminder(ctx: Context, atMs: Long?) {
        val store = ParkingStore(ctx)
        val active = store.active() ?: return
        active.reminderAtMs = atMs
        store.save(active)
        if (atMs == null) cancelReminder(ctx) else scheduleReminder(ctx, atMs)
    }

    fun scheduleReminder(ctx: Context, atMs: Long) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val pi = reminderPendingIntent(ctx)
        try {
            if (Build.VERSION.SDK_INT >= 31 && am.canScheduleExactAlarms())
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi)
            else
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi)
        } catch (_: Exception) {
            try { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi) } catch (_: Exception) {}
        }
    }

    fun cancelReminder(ctx: Context) {
        try {
            ctx.getSystemService(AlarmManager::class.java).cancel(reminderPendingIntent(ctx))
        } catch (_: Exception) {}
    }

    private fun reminderPendingIntent(ctx: Context): PendingIntent =
        PendingIntent.getBroadcast(ctx, 10,
            Intent(ctx, ParkingReceiver::class.java).setAction(ACTION_REMINDER),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    /** After reboot / app update: restore reminder + paid notification. */
    fun rescheduleAll(ctx: Context) {
        val active = ParkingStore(ctx).active() ?: return
        active.reminderAtMs?.let { if (it > System.currentTimeMillis()) scheduleReminder(ctx, it) }
        updatePaidNotification(ctx)
    }

    private fun geocodeAsync(ctx: Context, rec: ParkingRecord) {
        val lat = rec.lat ?: return; val lon = rec.lon ?: return
        Thread {
            try {
                @Suppress("DEPRECATION")
                val results = Geocoder(ctx, Locale("he")).getFromLocation(lat, lon, 1)
                val a = results?.firstOrNull() ?: return@Thread
                val addr = listOfNotNull(
                    listOfNotNull(a.thoroughfare, a.subThoroughfare).joinToString(" ").ifEmpty { null },
                    a.locality).joinToString(", ").ifEmpty { a.getAddressLine(0) }
                if (!addr.isNullOrEmpty()) {
                    val store = ParkingStore(ctx)
                    store.all().firstOrNull { it.id == rec.id }?.let {
                        it.address = addr; store.save(it)
                    }
                    updatePaidNotification(ctx)
                }
            } catch (_: Exception) {}
        }.apply { isDaemon = true; start() }
    }

    // ---------------- notifications ----------------
    private fun channels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(
            "parking", "חניה", NotificationManager.IMPORTANCE_LOW).apply {
            description = "מונה חניה בתשלום וחיפוש מיקום חניה"
        })
        nm.createNotificationChannel(NotificationChannel(
            "parking_reminder", "תזכורת חניה", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "תזכורת לסיום חניה בתשלום"
        })
    }

    private fun openParkingIntent(ctx: Context, requestCode: Int): PendingIntent =
        PendingIntent.getActivity(ctx, requestCode,
            Intent(ctx, MainActivity::class.java)
                .putExtra("open_parking", true)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun notifySearching(ctx: Context, on: Boolean) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (!on) { nm.cancel(NOTIF_SEARCH); return }
        channels(ctx)
        val n = NotificationCompat.Builder(ctx, "parking")
            .setSmallIcon(R.drawable.ic_shortcut)
            .setContentTitle("מחפש מיקום חניה…")
            .setContentText("שומר את מקום החניה, עד 2 דקות")
            .setContentIntent(openParkingIntent(ctx, 11))
            .setOngoing(true).setOnlyAlertOnce(true)
            .build()
        try { nm.notify(NOTIF_SEARCH, n) } catch (_: Exception) {}
    }

    /** Quiet ongoing notification with live elapsed for paid parking. */
    fun updatePaidNotification(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val active = ParkingStore(ctx).active()
        if (active == null || active.paid != PaidState.PAID) { nm.cancel(NOTIF_PAID); return }
        channels(ctx)
        val end = PendingIntent.getBroadcast(ctx, 12,
            Intent(ctx, ParkingReceiver::class.java).setAction(ACTION_END),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val where = active.address ?: "מיקום שמור"
        val n = NotificationCompat.Builder(ctx, "parking")
            .setSmallIcon(R.drawable.ic_shortcut)
            .setContentTitle("חניה בתשלום")
            .setContentText(where)
            .setWhen(active.startedAtMs)
            .setUsesChronometer(true)
            .setShowWhen(true)
            .setContentIntent(openParkingIntent(ctx, 13))
            .setOngoing(true).setOnlyAlertOnce(true)
            .addAction(0, "סיימתי חניה", end)
            .build()
        try { nm.notify(NOTIF_PAID, n) } catch (_: Exception) {}
    }

    fun showReminder(ctx: Context) {
        channels(ctx)
        val active = ParkingStore(ctx).active()
        if (active == null) return
        val elapsed = ParkingLogic.formatElapsed(active.elapsedMs(System.currentTimeMillis()))
        val extend = PendingIntent.getBroadcast(ctx, 14,
            Intent(ctx, ParkingReceiver::class.java).setAction(ACTION_EXTEND),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val end = PendingIntent.getBroadcast(ctx, 15,
            Intent(ctx, ParkingReceiver::class.java).setAction(ACTION_END),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(ctx, "parking_reminder")
            .setSmallIcon(R.drawable.ic_shortcut)
            .setContentTitle("תזכורת חניה")
            .setContentText("החניה פעילה כבר $elapsed" +
                (active?.address?.let { " · $it" } ?: ""))
            .setContentIntent(openParkingIntent(ctx, 16))
            .setAutoCancel(true)
            .addAction(0, "הארך בשעה", extend)
            .addAction(0, "סיימתי", end)
            .build()
        try {
            ctx.getSystemService(NotificationManager::class.java).notify(NOTIF_REMINDER, n)
        } catch (_: Exception) {}
    }
}

class ParkingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ParkingManager.ACTION_REMINDER -> ParkingManager.showReminder(context)
            ParkingManager.ACTION_END -> {
                ParkingManager.endActive(context)
                context.getSystemService(NotificationManager::class.java)
                    .cancel(ParkingManager.NOTIF_REMINDER)
            }
            ParkingManager.ACTION_EXTEND -> {
                ParkingManager.setReminder(context, System.currentTimeMillis() + 60 * 60_000L)
                context.getSystemService(NotificationManager::class.java)
                    .cancel(ParkingManager.NOTIF_REMINDER)
            }
            ParkingManager.ACTION_MANUAL ->
                ParkingManager.capture(context, "manual", System.currentTimeMillis())
            Intent.ACTION_BOOT_COMPLETED -> ParkingManager.rescheduleAll(context)
        }
    }
}
