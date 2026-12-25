package com.roman.obdcompanion

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp

/** Pure UI decisions (v1.5), unit-tested in UiLogicTest. */
object UiLogic {
    /**
     * Number+unit wrapped in bidi isolates (FSI..PDI) so RTL layout
     * cannot flip the order ("ל׳ 21.6") or scramble units like
     * ל׳/100ק״מ (screenshot 2026-12-21).
     */
    fun numUnit(text: String): String = "\u2068$text\u2069"

    /**
     * Consumption (v1.6): actual liters of the latest refuel over the
     * odometer distance since the previous one, sanity 5-25 L/100
     * and >=50 km segment. The fuel-rate integration fallback was
     * deleted with its calibration — it missed untracked trips and
     * produced implausible values (4.6 L/100); consumption simply
     * appears after the second recorded refuel.
     */
    fun consumptionL100(lastRefuelLiters: Double?, kmBetweenRefuels: Double?): Double? {
        if (lastRefuelLiters == null || lastRefuelLiters <= 0) return null
        if (kmBetweenRefuels == null || kmBetweenRefuels < 50.0) return null
        val seg = lastRefuelLiters / kmBetweenRefuels * 100.0
        return if (seg in 5.0..25.0) seg else null
    }

    /**
     * Last-known display value: live wins; otherwise the persisted
     * value, flagged stale so the UI can dim it and show its age.
     */
    data class Known(val liters: Double?, val pct: Double?, val odometerKm: Double?,
                     val atMs: Long, val stale: Boolean, val missingLiters: Double? = null)

    /** Display fuel derived from a raw sender reading (v1.8.2). */
    data class DisplayFuel(val liters: Double, val pct: Double, val missingLiters: Double)

    /**
     * Truth display (v1.8.2): the cluster sender saturates at
     * [sensorFullLiters] (47.2) on a truly full [tankLiters] (50)
     * tank, so percent = sensor / sensorFull and displayed liters =
     * percent x tank. Full shows 50 L / 100%, missing-to-full is
     * tank minus displayed. A reading within 0.6 sensor-liters of
     * full snaps to full: the sender steps in 0.5 L and the smoothed
     * value settles just under the raw full step, which otherwise
     * showed 49.8 L / 100% right after a full fill. Raw sensor
     * liters stay internal (detection/calibration), never displayed
     * as the amount in the tank.
     */
    fun displayFuel(sensorLiters: Double?, tankLiters: Double,
                    sensorFullLiters: Double): DisplayFuel? {
        if (sensorLiters == null || !sensorLiters.isFinite()) return null
        if (tankLiters <= 0 || sensorFullLiters <= 0) return null
        val pct = if (sensorLiters >= sensorFullLiters - 0.6) 100.0
            else (sensorLiters / sensorFullLiters * 100.0).coerceIn(0.0, 100.0)
        val liters = pct / 100.0 * tankLiters
        return DisplayFuel(liters, pct, maxOf(0.0, tankLiters - liters))
    }

    /**
     * Percent is always derived from liters and tank size, clamped
     * 0-100 (v1.8.1). A stored percent went stale (47.0 L shown as
     * 23% after disconnect, 2026-12-25) because saved liters updated
     * on every reading while the saved percent was the refuel
     * baseline, updated only on a session's first reading. The
     * Since v1.8.2 display/HA go through displayFuel (sender-full
     * calibration); this plain ratio remains for generic callers.
     */
    fun fuelPct(liters: Double?, tankLiters: Double): Double? {
        if (liters == null || !liters.isFinite() || tankLiters <= 0) return null
        return (liters / tankLiters * 100.0).coerceIn(0.0, 100.0)
    }

    /** [liveLiters]/[savedLiters] are raw sender liters; the returned
     *  liters/pct/missing are display truth (see displayFuel). */
    fun lastKnown(liveLiters: Double?, liveOdo: Double?, liveAtMs: Long,
                  savedLiters: Double, savedOdo: Double, savedAtMs: Long,
                  connected: Boolean, tankLiters: Double,
                  sensorFullLiters: Double = tankLiters): Known {
        if (connected && (liveLiters != null || liveOdo != null)) {
            val d = displayFuel(liveLiters, tankLiters, sensorFullLiters)
            return Known(d?.liters, d?.pct, liveOdo, liveAtMs, stale = false,
                missingLiters = d?.missingLiters)
        }
        // Disconnected (or connected but nothing read yet): saved sender
        // liters, display derived from them — never a stored percent.
        val sensor = savedLiters.takeIf { it >= 0 }
        val d = displayFuel(sensor, tankLiters, sensorFullLiters)
        return Known(d?.liters, d?.pct,
            savedOdo.takeIf { it > 0 }, savedAtMs,
            stale = sensor != null || savedOdo > 0, missingLiters = d?.missingLiters)
    }

    /** "עודכן לפני 12 דק׳" / "עודכן אתמול 22:04" / "עודכן 18/12 08:30". */
    fun updatedText(atMs: Long, nowMs: Long): String {
        if (atMs <= 0) return ""
        val diffMin = (nowMs - atMs) / 60_000L
        val time = SimpleDateFormat("HH:mm", Locale("he")).format(Date(atMs))
        return when {
            diffMin < 1 -> "עודכן עכשיו"
            diffMin < 60 -> "עודכן לפני $diffMin דק׳"
            diffMin < 24 * 60 && sameDay(atMs, nowMs) -> "עודכן היום $time"
            diffMin < 48 * 60 -> "עודכן אתמול $time"
            else -> "עודכן " + SimpleDateFormat("dd/MM HH:mm", Locale("he")).format(Date(atMs))
        }
    }

    private fun sameDay(a: Long, b: Long): Boolean {
        val ca = Calendar.getInstance().apply { timeInMillis = a }
        val cb = Calendar.getInstance().apply { timeInMillis = b }
        return ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR) &&
            ca.get(Calendar.DAY_OF_YEAR) == cb.get(Calendar.DAY_OF_YEAR)
    }

    /** Map zoom that frames a distance: street level close, city far. */
    fun zoomForDistanceM(distanceM: Double): Double = when {
        distanceM < 60 -> 19.0
        distanceM < 150 -> 18.0
        distanceM < 400 -> 17.0
        distanceM < 1000 -> 16.0
        distanceM < 2500 -> 15.0
        distanceM < 6000 -> 14.0
        distanceM < 15000 -> 13.0
        else -> 12.0
    }

    /** Bounds (lat/lon deltas) framing two points with padding. */
    fun boundsPaddingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = abs(lat2 - lat1)
        val dLon = abs(lon2 - lon1) * cos(Math.toRadians((lat1 + lat2) / 2))
        // At least ~80 m of context so close markers don't fill the map.
        return maxOf(dLat, dLon, 0.0007) * 0.35
    }

    /**
     * Time-based heading smoothing (v1.6.1): alpha derives from the
     * elapsed time between samples, so the settle time is the same
     * at any sample rate. The old fixed alpha=0.25 applied once per
     * second took ~8 s to settle a 90-degree turn ("rotates
     * slowly", 2026-12-21). Tau was 250 ms until v1.7.1, when
     * Roman reported the navigation map rotation still trembling
     * and asked for simple over precise: fixed tau=700 ms, no
     * adaptivity, so a sharp turn catches up in about two
     * seconds and compass noise mostly never reaches the map.
     * v1.8.0: no dead band at all — the single ~10 Hz draw loop
     * advances the displayed heading in small steps, and the old
     * dead zones (1.5 degrees here, 3 degrees + 100 ms in the UI)
     * only fought each other and made rotation step. Shortest
     * way round, so 350 -> 10 crosses 0, not 180.
     */
    fun smoothHeadingTimed(current: Double?, target: Double, dtMs: Long,
                           tauMs: Double = 700.0): Double {
        val t = (target % 360 + 360) % 360
        if (current == null) return t
        var diff = (t - current) % 360.0
        if (diff > 180) diff -= 360
        if (diff < -180) diff += 360
        val dt = dtMs.coerceIn(0L, 1000L).toDouble()
        val alpha = 1.0 - exp(-dt / tauMs)
        return ((current + diff * alpha) % 360 + 360) % 360
    }

    /**
     * Displayed "me" point smoothing (v1.7.2, retuned v1.8.0): the
     * point that draws the marker and anchors the navigation map
     * chases each accepted fix instead of jumping to it. Since
     * v1.8.0 the chase runs in the single ~10 Hz draw loop, so it
     * interpolates between 1 Hz fixes in small steps together with
     * the displayed heading; same fixed tau=700 ms as the heading,
     * simple, no adaptivity. A sub-metre remainder does not move
     * the display at all, so standing still stays still. Steady
     * walking is followed with a lag of about a metre.
     * Distance/bearing to the car still use the raw fix.
     */
    fun smoothDisplayPoint(currentLat: Double?, currentLon: Double?,
                           targetLat: Double, targetLon: Double,
                           dtMs: Long, tauMs: Double = 700.0): Pair<Double, Double> {
        if (currentLat == null || currentLon == null) return targetLat to targetLon
        val dLatM = (targetLat - currentLat) * 111_320.0
        val dLonM = (targetLon - currentLon) * 111_320.0 *
            cos(Math.toRadians(currentLat))
        if (kotlin.math.hypot(dLatM, dLonM) <= 1.0) return currentLat to currentLon
        val dt = dtMs.coerceIn(0L, 5000L).toDouble()
        val alpha = 1.0 - exp(-dt / tauMs)
        return (currentLat + (targetLat - currentLat) * alpha) to
            (currentLon + (targetLon - currentLon) * alpha)
    }

    /** Finite, in-range coordinates only (v1.6.2 parking crash guard). */
    fun validLatLon(lat: Double, lon: Double): Boolean =
        lat.isFinite() && lon.isFinite() && lat in -85.0..85.0 && lon in -180.0..180.0

    /**
     * Navigation zoom target, continuous (v1.8.0): same geometry as
     * ParkingLogic.navZoom (car kept on screen from the bottom
     * anchor, clamped 14..19) but without its 0.5 bucketing, which
     * made the map jump in half steps. The draw loop smooths the
     * displayed zoom toward this target every tick. Constants
     * mirror ParkingLogic (anchor 0.75, usable 0.9 of it).
     */
    fun navZoomContinuous(distanceM: Double, mapHeightPx: Int, lat: Double): Double {
        if (mapHeightPx <= 0 || !distanceM.isFinite()) return 17.0
        val usablePx = mapHeightPx * 0.75 * 0.9
        val needMpp = (distanceM / usablePx).coerceAtLeast(0.05)
        val zoom = kotlin.math.log2(
            156543.03392 * cos(Math.toRadians(lat)) / needMpp)
        return zoom.coerceIn(14.0, 19.0)
    }

    /** Displayed zoom chasing its target, same fixed tau as heading. */
    fun smoothZoom(current: Double?, target: Double, dtMs: Long,
                   tauMs: Double = 700.0): Double {
        if (current == null) return target
        val dt = dtMs.coerceIn(0L, 1000L).toDouble()
        val alpha = 1.0 - exp(-dt / tauMs)
        return current + (target - current) * alpha
    }

    /** Heading-up rotation only when moving or heading is trustworthy. */
    fun mapRotationDeg(headingDeg: Double?, speedMps: Float, headingUp: Boolean): Float {
        if (!headingUp || headingDeg == null) return 0f
        return (-headingDeg).toFloat()
    }

    /** One priority banner only: codes > low fuel > paid parking > auto-start failure. */
    enum class Banner { CODES, LOW_FUEL, PAID_PARKING, AUTOSTART_FAIL, NONE }
    fun banner(totalCodes: Int, milOn: Boolean, fuelPct: Double?,
               paidParkingActive: Boolean, autoStartFailed: Boolean): Banner = when {
        totalCodes > 0 || milOn -> Banner.CODES
        fuelPct != null && fuelPct in 0.0..15.0 -> Banner.LOW_FUEL
        paidParkingActive -> Banner.PAID_PARKING
        autoStartFailed -> Banner.AUTOSTART_FAIL
        else -> Banner.NONE
    }
}
