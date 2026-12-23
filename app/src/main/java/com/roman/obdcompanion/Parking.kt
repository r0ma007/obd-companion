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
 * at the moment parking starts — engine off (v1.7.0, provisional until
 * confirmed), adapter disconnect / manual stop / "חניתי פה" button —
 * never sampled during a drive. Records live only on the phone: not
 * in the diagnostics log, not sent to Home Assistant.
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

data class Fix(val lat: Double, val lon: Double, val accuracyM: Float, val atMs: Long,
               val provider: String = "") {
    val isGps get() = provider == LocationManager.GPS_PROVIDER
}

/** Pure logic, unit-tested in ParkingTest. */
object ParkingLogic {
    const val GOOD_ACCURACY_M = 20f
    /** v1.7.0: short bounded window; fixes are averaged, not single. */
    const val SEARCH_WINDOW_MS = 45_000L
    const val MANUAL_WINDOW_MS = 30_000L
    /** Engine-off capture collects fixes for this long, in the car. */
    const val ENGINE_OFF_WINDOW_MS = 30_000L
    /**
     * v1.7.0 start-stop guard: an engine-off capture is provisional
     * for this long. Fixes are collected immediately (phone still in
     * the car) but no record is saved until the engine stays off /
     * the ECU stays silent for the whole delay, or a disconnect/stop
     * confirms it sooner. Engine restart or driving cancels it, so a
     * traffic-light start-stop stop never becomes a parking.
     */
    const val ENGINE_OFF_CONFIRM_MS = 45_000L
    /** Early finish: this many consistent GPS fixes at this accuracy. */
    const val EARLY_FIX_COUNT = 3
    const val EARLY_ACCURACY_M = 10f
    const val EARLY_SPREAD_M = 15.0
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

    /**
     * v1.7.0 capture quality: average the good fixes instead of
     * keeping one noisy sample. GPS wins outright — network fixes are
     * used only when no GPS fix arrived in the window. Outliers far
     * from the median are trimmed, the rest are weighted by
     * 1/accuracy^2. Estimated accuracy combines the samples' accuracy
     * with their spread, never claiming better than 3 m.
     */
    fun aggregateFixes(fixes: List<Fix>): Fix? {
        if (fixes.isEmpty()) return null
        val gps = fixes.filter { it.isGps }
        var pool = if (gps.isNotEmpty()) gps else fixes
        val decent = pool.filter { it.accuracyM <= 50f }
        if (decent.isNotEmpty()) pool = decent
        val medLat = median(pool.map { it.lat }); val medLon = median(pool.map { it.lon })
        val trimmed = pool.filter {
            haversineM(medLat, medLon, it.lat, it.lon) <= maxOf(25.0, 2.0 * it.accuracyM)
        }.ifEmpty { pool }
        var wSum = 0.0; var latSum = 0.0; var lonSum = 0.0
        for (f in trimmed) {
            val w = 1.0 / (f.accuracyM.toDouble().coerceAtLeast(3.0).let { it * it })
            wSum += w; latSum += f.lat * w; lonSum += f.lon * w
        }
        val lat = latSum / wSum; val lon = lonSum / wSum
        val medAcc = median(trimmed.map { it.accuracyM.toDouble() })
        val spread = trimmed.maxOf { haversineM(lat, lon, it.lat, it.lon) }
        val est = maxOf(3.0, medAcc / sqrt(trimmed.size.toDouble()), spread / 2.0)
            .coerceAtMost(trimmed.minOf { it.accuracyM }.toDouble().coerceAtLeast(3.0))
        return Fix(lat, lon, est.toFloat(), trimmed.maxOf { it.atMs },
            if (gps.isNotEmpty()) LocationManager.GPS_PROVIDER else trimmed.first().provider)
    }

    private fun median(values: List<Double>): Double {
        val s = values.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2.0
    }

    /** Early finish check: enough consistent, accurate GPS fixes. */
    fun consistentGoodFixes(fixes: List<Fix>): Boolean {
        val good = fixes.filter { it.isGps && it.accuracyM <= EARLY_ACCURACY_M }
        if (good.size < EARLY_FIX_COUNT) return false
        val agg = aggregateFixes(good) ?: return false
        return good.all { haversineM(agg.lat, agg.lon, it.lat, it.lon) <= EARLY_SPREAD_M }
    }

    /**
     * Reject a capture sample that jumps implausibly from the fixes
     * already collected while parked (stationary phone). A lone far
     * sample is noise; the aggregate trim is the second line.
     */
    fun isCaptureOutlier(collected: List<Fix>, candidate: Fix): Boolean {
        val gps = collected.filter { it.isGps }
        val pool = if (candidate.isGps && gps.isNotEmpty()) gps else collected
        if (pool.size < 2) return false
        val agg = aggregateFixes(pool) ?: return false
        val jump = haversineM(agg.lat, agg.lon, candidate.lat, candidate.lon)
        return jump > maxOf(60.0, agg.accuracyM + candidate.accuracyM + 30.0)
    }

    enum class MeDecision { ACCEPT, REJECT, HOLD_OUTLIER }

    /**
     * v1.7.0 "אני" jump filter for the parking tab. The tab listens
     * to GPS and network; a coarse network fix used to teleport the
     * marker for a fraction of a second. Rules: stale fixes and
     * network fixes while GPS is fresh are rejected, very coarse
     * fixes lose to a better current one, and a jump faster than
     * walking is held — accepted only if the next fix lands near
     * the held one (a real correction, not a glitch).
     */
    fun acceptMeFix(current: Fix?, candidate: Fix, pendingOutlier: Fix?,
                    nowMs: Long): MeDecision {
        if (nowMs - candidate.atMs > 30_000L) return MeDecision.REJECT
        if (current == null) return if (candidate.accuracyM <= 100f)
            MeDecision.ACCEPT else MeDecision.REJECT
        if (candidate.atMs <= current.atMs) return MeDecision.REJECT
        if (!candidate.isGps && current.isGps && nowMs - current.atMs < 10_000L)
            return MeDecision.REJECT
        if (candidate.accuracyM > 75f && current.accuracyM < candidate.accuracyM)
            return MeDecision.REJECT
        val dtSec = (candidate.atMs - current.atMs) / 1000.0
        val jump = haversineM(current.lat, current.lon, candidate.lat, candidate.lon)
        val plausible = maxOf(30.0, dtSec * 4.0 + current.accuracyM + candidate.accuracyM)
        if (jump <= plausible) return MeDecision.ACCEPT
        if (pendingOutlier != null &&
            haversineM(pendingOutlier.lat, pendingOutlier.lon, candidate.lat, candidate.lon) <= 30.0)
            return MeDecision.ACCEPT
        return MeDecision.HOLD_OUTLIER
    }

    // ---- navigation view math (v1.7.0) ----
    /** "אני" anchor: bottom-center of the map, this fraction down. */
    const val NAV_ANCHOR_Y_FRAC = 0.75
    const val NAV_MIN_ZOOM = 14.0
    const val NAV_MAX_ZOOM = 19.0

    fun metersPerPixel(lat: Double, zoom: Double): Double =
        156543.03392 * cos(Math.toRadians(lat)) / Math.pow(2.0, zoom)

    /**
     * Zoom that keeps the car on screen from the bottom anchor,
     * clamped: beyond the clamp the edge arrow takes over. Bucketed
     * to half steps so the map does not breathe on every fix.
     */
    fun navZoom(distanceM: Double, mapHeightPx: Int, lat: Double): Double {
        if (mapHeightPx <= 0) return 17.0
        val usablePx = mapHeightPx * NAV_ANCHOR_Y_FRAC * 0.9
        val needMpp = (distanceM / usablePx).coerceAtLeast(0.05)
        val zoom = kotlin.math.log2(156543.03392 * cos(Math.toRadians(lat)) / needMpp)
        val bucketed = Math.round(zoom * 2.0) / 2.0
        return bucketed.coerceIn(NAV_MIN_ZOOM, NAV_MAX_ZOOM)
    }

    /** Map center must sit this far ahead of "אני" along the heading. */
    fun navCenterOffsetM(mapHeightPx: Int, lat: Double, zoom: Double): Double =
        (NAV_ANCHOR_Y_FRAC - 0.5) * mapHeightPx * metersPerPixel(lat, zoom)

    data class EdgeArrow(val xPx: Double, val yPx: Double,
                         val offScreen: Boolean, val behind: Boolean)

    /**
     * Where the car falls on screen in navigation view (me anchored
     * bottom-center, heading up), clamped to the map edge with an
     * inset when off screen. [relativeBearingDeg] is bearing-to-car
     * minus heading: 0 ahead (top), ±180 behind (bottom).
     */
    fun edgeArrow(relativeBearingDeg: Double, distanceM: Double,
                  mapWidthPx: Int, mapHeightPx: Int, lat: Double, zoom: Double,
                  insetPx: Double): EdgeArrow {
        val rel = Math.toRadians(((relativeBearingDeg % 360.0) + 360.0) % 360.0)
        val mpp = metersPerPixel(lat, zoom)
        val anchorX = mapWidthPx / 2.0
        val anchorY = mapHeightPx * NAV_ANCHOR_Y_FRAC
        val x = anchorX + sin(rel) * distanceM / mpp
        val y = anchorY - cos(rel) * distanceM / mpp
        val off = x < insetPx || x > mapWidthPx - insetPx ||
            y < insetPx || y > mapHeightPx - insetPx
        val relDeg = ((relativeBearingDeg % 360.0) + 360.0) % 360.0
        return EdgeArrow(
            x.coerceIn(insetPx, mapWidthPx - insetPx),
            y.coerceIn(insetPx, mapHeightPx - insetPx),
            off, relDeg in 135.0..225.0)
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

/**
 * Engine-off parking trigger (v1.7.0). Pure state machine fed by the
 * poll loop; unit-tested in ParkingTest.
 *
 * Candidate: engine was running (rpm >= [RUNNING_RPM]), then rpm
 * reads ~0 twice in a row at standstill, or the ECU goes silent
 * (rpm NO DATA) right after running at standstill — the Kona sleeps
 * soon after switch-off. The candidate starts a provisional location
 * capture immediately, while the phone is still in the car.
 *
 * Start-stop guard: the candidate is only confirmed after
 * [ParkingLogic.ENGINE_OFF_CONFIRM_MS] with the engine still off.
 * An rpm comeback or driving cancels it, so a traffic-light stop
 * never saves a parking. Disconnect/stop confirm sooner (handled by
 * the service, which owns those events).
 */
class EngineOffDetector {
    enum class Event { NONE, CANDIDATE, CANCELLED, CONFIRMED }

    companion object {
        const val RUNNING_RPM = 400.0
        const val ZERO_RPM = 50.0
        const val STANDSTILL_KMH = 1.0
        const val MOVING_KMH = 3.0
    }

    private var sawRunning = false
    private var zeroCount = 0
    private var firstZeroAtMs = 0L
    private var silenceCount = 0
    private var lastSpeedKmh: Double? = null
    var candidateSinceMs = 0L
        private set
    val hasCandidate get() = candidateSinceMs > 0L

    fun reset() {
        sawRunning = false; zeroCount = 0; silenceCount = 0
        candidateSinceMs = 0L; lastSpeedKmh = null
    }

    /**
     * One poll cycle. [rpm] null = NO DATA / no answer this cycle.
     * [drove] = the car actually drove this connection; switching
     * the engine on and off while already parked is not a new parking.
     */
    fun onReading(rpm: Double?, speedKmh: Double?, drove: Boolean, nowMs: Long): Event {
        if (speedKmh != null) lastSpeedKmh = speedKmh
        val speed = speedKmh ?: lastSpeedKmh
        if (rpm != null && rpm >= RUNNING_RPM) {
            sawRunning = true; zeroCount = 0; silenceCount = 0
            if (hasCandidate) { candidateSinceMs = 0L; return Event.CANCELLED }
            return Event.NONE
        }
        if (speed != null && speed > MOVING_KMH) {
            zeroCount = 0; silenceCount = 0
            if (hasCandidate) { candidateSinceMs = 0L; sawRunning = false; return Event.CANCELLED }
            return Event.NONE
        }
        if (!sawRunning || !drove || hasCandidate) return tick(nowMs)
        val standstill = speed != null && speed <= STANDSTILL_KMH
        if (!standstill) { zeroCount = 0; silenceCount = 0; return Event.NONE }
        when {
            rpm != null && rpm <= ZERO_RPM -> {
                if (zeroCount == 0) firstZeroAtMs = nowMs
                zeroCount++; silenceCount = 0
                if (zeroCount >= 2) {
                    candidateSinceMs = firstZeroAtMs
                    return Event.CANDIDATE
                }
            }
            rpm == null -> {
                silenceCount++
                if (silenceCount >= 3) {
                    candidateSinceMs = nowMs
                    return Event.CANDIDATE
                }
            }
            else -> { zeroCount = 0; silenceCount = 0 }
        }
        return Event.NONE
    }

    /** Confirm a candidate whose engine stayed off long enough. */
    fun tick(nowMs: Long): Event {
        if (hasCandidate && nowMs - candidateSinceMs >= ParkingLogic.ENGINE_OFF_CONFIRM_MS) {
            candidateSinceMs = 0L; sawRunning = false; zeroCount = 0; silenceCount = 0
            return Event.CONFIRMED
        }
        return Event.NONE
    }

    /** Candidate resolved outside (disconnect/stop confirmed it). */
    fun clearCandidate() { candidateSinceMs = 0L; sawRunning = false }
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
     * One running capture search (v1.7.0). A normal capture saves its
     * record immediately and fills in the averaged fix at the end.
     * A provisional engine-off capture collects fixes at once but
     * saves nothing until confirmed (engine stayed off, disconnect,
     * stop) — cancelled instead if the engine restarts (start-stop).
     */
    private class CaptureSession(
        val source: String, val startedAtMs: Long, val provisional: Boolean) {
        val fixes = mutableListOf<Fix>()
        val callbacks = mutableListOf<(ParkingRecord) -> Unit>()
        var recordId: Long? = null
        var searchDone = false
        var confirmed = !provisional
        var cancelled = false
        var resultFix: Fix? = null
        lateinit var thread: HandlerThread
        lateinit var handler: Handler
        lateinit var listener: LocationListener
    }

    private var session: CaptureSession? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    val hasProvisional: Boolean get() = synchronized(captureLock) {
        session?.let { it.provisional && !it.confirmed && !it.cancelled } == true
    }

    /**
     * Capture parking location in a short search window, averaging
     * the good GPS fixes (v1.7.0; network only if no GPS arrived).
     * [startedAtMs] is the engine-off/disconnect/press time — the
     * timer never loses search time. Callback (main thread) gets
     * the saved record.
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
        // A disconnect/stop/manual capture confirms a pending
        // engine-off candidate instead of starting a second search:
        // its fixes were collected in the car and are better.
        synchronized(captureLock) {
            val s = session
            if (s != null && s.provisional && !s.confirmed && !s.cancelled) {
                onDone?.let { s.callbacks += it }
                return confirmLocked(appCtx, s)
            }
        }
        return startCapture(appCtx, source, startedAtMs, provisional = false, onDone)
    }

    /**
     * Engine-off candidate (v1.7.0): start collecting fixes now,
     * save only on confirmation. Auto-confirms after
     * [ParkingLogic.ENGINE_OFF_CONFIRM_MS] unless cancelled first.
     */
    fun startProvisional(ctx: Context, startedAtMs: Long): Boolean {
        val appCtx = ctx.applicationContext
        if (!ParkingStore(appCtx).autoEnabled) {
            AppLog.log("Parking capture skipped: auto capture disabled in settings")
            return false
        }
        val started = startCapture(appCtx, "auto", startedAtMs, provisional = true, null)
        if (started) {
            val delay = (startedAtMs + ParkingLogic.ENGINE_OFF_CONFIRM_MS -
                System.currentTimeMillis()).coerceAtLeast(0L)
            mainHandler.postDelayed({
                synchronized(captureLock) {
                    val s = session
                    if (s != null && s.provisional && !s.confirmed && !s.cancelled &&
                        s.startedAtMs == startedAtMs) confirmLocked(appCtx, s)
                }
            }, delay)
        }
        return started
    }

    /** Engine restarted / driving again: discard the candidate. */
    fun cancelProvisional(ctx: Context, reason: String) {
        val s: CaptureSession?
        synchronized(captureLock) {
            s = session
            if (s == null || !s.provisional || s.confirmed || s.cancelled) return
            s.cancelled = true
            if (s.searchDone) session = null
            searching = false
        }
        AppLog.log("Engine-off parking candidate cancelled ($reason) — no record saved")
        val sess = s ?: return
        if (sess.searchDone) notifySearching(ctx.applicationContext, false)
        if (!sess.searchDone) {
            val appCtx = ctx.applicationContext
            try { sess.handler.post { finishSearch(sess, appCtx) } } catch (_: Exception) {}
        }
    }

    /** Disconnect/stop confirms the candidate. Returns search-running. */
    fun confirmProvisional(ctx: Context): Boolean = synchronized(captureLock) {
        val s = session
        if (s == null || !s.provisional || s.confirmed || s.cancelled) false
        else confirmLocked(ctx.applicationContext, s)
    }

    /** Caller holds captureLock. Saves the record; fills fix if ready. */
    private fun confirmLocked(appCtx: Context, s: CaptureSession): Boolean {
        s.confirmed = true
        val rec = saveRecord(appCtx, s.source, s.startedAtMs,
            if (s.searchDone) s.resultFix else null)
        s.recordId = rec.id
        AppLog.log("Parking record saved, searching location (source=${s.source}" +
            (if (s.provisional) ", engine-off confirmed" else "") + ")")
        if (s.searchDone) {
            session = null
            searching = false
            notifySearching(appCtx, false)
            if (s.resultFix != null && rec.address == null) geocodeAsync(appCtx, rec)
            val callbacks = s.callbacks.toList(); s.callbacks.clear()
            mainHandler.post { callbacks.forEach { it(rec) } }
            return false
        }
        return true
    }

    private fun startCapture(appCtx: Context, source: String, startedAtMs: Long,
                             provisional: Boolean,
                             onDone: ((ParkingRecord) -> Unit)?): Boolean {
        val store = ParkingStore(appCtx)
        if (source == "auto" && !store.autoEnabled) {
            AppLog.log("Parking capture skipped: auto capture disabled in settings"); return false
        }
        if (!hasLocationPermission(appCtx)) {
            if (provisional) {
                AppLog.log("Engine-off parking candidate skipped: no location permission")
                return false
            }
            // Time-only record: the timer still works, location can be
            // added later with the manual button. Never invent a place.
            val rec = saveRecord(appCtx, source, startedAtMs, null)
            AppLog.log("Parking record saved (time only, no location permission)")
            onDone?.let { mainHandler.post { it(rec) } }
            return false
        }
        val s = CaptureSession(source, startedAtMs, provisional)
        synchronized(captureLock) {
            val running = session
            if (running != null && !running.cancelled && !running.searchDone) {
                // Manual during auto search: attach, never silently drop.
                AppLog.log("Parking capture merged into running location search (source=$source)")
                onDone?.let { running.callbacks += it }
                return true
            }
            if (running != null && running.provisional && !running.confirmed &&
                !running.cancelled) {
                // Search finished, awaiting confirmation: keep it.
                onDone?.let { running.callbacks += it }
                return false
            }
            session = s
            searching = true
            onDone?.let { s.callbacks += it }
        }
        if (!provisional) {
            // Persist a time-only record NOW (review 1.5): if the
            // process dies during the search, only the location is
            // lost, not the parking/timer.
            synchronized(captureLock) {
                val rec = saveRecord(appCtx, source, startedAtMs, null)
                s.recordId = rec.id
            }
            AppLog.log("Parking record saved, searching location (source=$source)")
        } else {
            AppLog.log("Engine-off parking candidate: collecting location, " +
                "confirming in ${ParkingLogic.ENGINE_OFF_CONFIRM_MS / 1000}s if engine stays off")
        }
        notifySearching(appCtx, true)
        val windowMs = when {
            provisional -> ParkingLogic.ENGINE_OFF_WINDOW_MS
            source == "manual" -> ParkingLogic.MANUAL_WINDOW_MS
            else -> ParkingLogic.SEARCH_WINDOW_MS
        }
        val searchStartMs = System.currentTimeMillis()
        s.thread = HandlerThread("parking-location").apply { start() }
        s.handler = Handler(s.thread.looper)
        val lm = appCtx.getSystemService(LocationManager::class.java)
        s.listener = object : LocationListener {
            override fun onLocationChanged(loc: Location) {
                if (loc.time < searchStartMs - 30_000L) return // cached old fix
                if (!UiLogic.validLatLon(loc.latitude, loc.longitude)) return
                val cand = Fix(loc.latitude, loc.longitude,
                    if (loc.hasAccuracy()) loc.accuracy else 999f, loc.time,
                    loc.provider ?: "")
                synchronized(captureLock) {
                    if (s.cancelled || s.searchDone) return
                    if (ParkingLogic.isCaptureOutlier(s.fixes, cand)) {
                        AppLog.log("Parking fix rejected as outlier " +
                            "(provider=${cand.provider}, acc=${cand.accuracyM.toInt()}m)")
                        return
                    }
                    s.fixes += cand
                }
                val elapsed = System.currentTimeMillis() - searchStartMs
                if (elapsed >= 6_000L &&
                    ParkingLogic.consistentGoodFixes(synchronized(captureLock) { s.fixes.toList() }))
                    s.handler.post { finishSearch(s, appCtx) }
            }
            @Deprecated("deprecated in API 29") override fun onStatusChanged(p: String?, ss: Int, e: Bundle?) {}
            override fun onProviderEnabled(p: String) {}
            override fun onProviderDisabled(p: String) {}
        }
        s.handler.post {
            var requested = false
            for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                try {
                    if (lm.isProviderEnabled(provider)) {
                        lm.requestLocationUpdates(provider,
                            if (provider == LocationManager.GPS_PROVIDER) 1000L else 2000L,
                            0f, s.listener, s.thread.looper)
                        requested = true
                    }
                } catch (_: Exception) {}
            }
            if (!requested) finishSearch(s, appCtx)
            else s.handler.postDelayed({ finishSearch(s, appCtx) }, windowMs)
        }
        return true
    }

    /** Search window ended (or early finish / cancel). Location thread. */
    private fun finishSearch(s: CaptureSession, appCtxOrNull: Context?) {
        val appCtx = appCtxOrNull ?: return
        val lm = appCtx.getSystemService(LocationManager::class.java)
        var callbacks: List<(ParkingRecord) -> Unit> = emptyList()
        var rec: ParkingRecord? = null
        synchronized(captureLock) {
            if (s.searchDone) return
            s.searchDone = true
            try { lm.removeUpdates(s.listener) } catch (_: Exception) {}
            s.thread.quitSafely()
            if (s.cancelled) {
                if (session === s) session = null
                searching = false
                notifySearching(appCtx, false)
                return
            }
            val fixes = s.fixes.toList()
            s.resultFix = ParkingLogic.aggregateFixes(fixes)
                ?: lastKnownRecent(appCtx)
            AppLog.log("Parking location search done: ${fixes.size} fixes " +
                "(${fixes.count { it.isGps }} GPS), " +
                (s.resultFix?.let { "accuracy ±${it.accuracyM.toInt()}m" } ?: "no fix"))
            if (!s.confirmed) {
                // Provisional: hold the fix until confirmation.
                searching = false
                return
            }
            if (session === s) session = null
            searching = false
            callbacks = s.callbacks.toList(); s.callbacks.clear()
            val fix = s.resultFix
            // Update ONLY the record created for this capture: if the
            // user ended/deleted it or drove off during the search,
            // never resurrect an active parking (review 1.6.3). A
            // good early fix is not overwritten by a later capture.
            val existing = s.recordId?.let { id ->
                ParkingStore(appCtx).all().firstOrNull { it.id == id }
            }
            rec = when {
                existing == null -> null // deleted meanwhile: stay deleted
                fix == null -> existing
                existing.lat == null ||
                    (existing.accuracyM ?: 999f) > fix.accuracyM -> {
                    existing.lat = fix.lat; existing.lon = fix.lon
                    existing.accuracyM = fix.accuracyM; existing.address = null
                    ParkingStore(appCtx).save(existing)
                    existing
                }
                else -> existing
            }
        }
        notifySearching(appCtx, false)
        val r = rec ?: return
        if (s.resultFix != null && r.address == null) geocodeAsync(appCtx, r)
        mainHandler.post { callbacks.forEach { it(r) } }
    }

    private fun lastKnownRecent(ctx: Context): Fix? {
        if (!hasLocationPermission(ctx)) return null
        val lm = ctx.getSystemService(LocationManager::class.java)
        val found = mutableListOf<Fix>()
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER)) {
            try {
                val loc = lm.getLastKnownLocation(provider) ?: continue
                if (System.currentTimeMillis() - loc.time > 2 * 60_000L) continue
                found += Fix(loc.latitude, loc.longitude,
                    if (loc.hasAccuracy()) loc.accuracy else 999f, loc.time, provider)
            } catch (_: Exception) {}
        }
        // GPS last-known beats a fresher coarse network one.
        return found.filter { it.isGps }.minByOrNull { it.accuracyM }
            ?: found.minByOrNull { it.accuracyM }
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
            .setContentText("שומר את מקום החניה")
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
