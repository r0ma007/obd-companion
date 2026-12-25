package com.roman.obdcompanion

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import kotlin.math.abs
import kotlin.math.round

/**
 * Smart refuel detection (v1.5) simplified to zero-touch (v1.6,
 * see REFUEL-REVIEW.md): a stable fuel step up while parked (or
 * between sessions) creates one ordinary record immediately —
 * approved by default, no pending state, no banner. A quiet
 * notification is only a heads-up; correction/deletion live in
 * history with no time pressure. Calibration is derived from
 * history: median pump/gauge ratio over the last actively
 * confirmed refuels only. Auto estimates never teach.
 */

data class CalibSample(val pumpLiters: Double, val levelBefore: Double,
                       val levelAfter: Double, val confirmed: Boolean)

/** Pure logic, unit-tested in RefuelTest. */
object RefuelLogic {
    /** Roman's threshold: rise >20% of tank (~9.4L on 47L), stable. Smaller refuels are manual. */
    fun thresholdLiters(tankLiters: Double) = tankLiters * 0.20

    /** Stable level = median of last 3 parked samples, spread <= 1.5 L. */
    fun stableLevel(samples: List<Double>): Double? {
        if (samples.size < 3) return null
        val last3 = samples.takeLast(3)
        if (last3.max() - last3.min() > 1.5) return null
        return last3.sorted()[1]
    }

    /**
     * Early candidate when driving starts right after refueling:
     * median of the first few readings (even moving) vs the last
     * stable pre-refuel baseline. The 20% step dwarfs driving noise
     * (~±2 L), so a loose spread is safe; estimate is refined at the
     * next stable stop shortly after.
     */
    fun earlyCandidate(baselineLiters: Double?, earlySamples: List<Double>,
                       tankLiters: Double): Double? {
        if (baselineLiters == null || earlySamples.size < 3) return null
        val med = median(earlySamples) ?: return null
        if (earlySamples.max() - earlySamples.min() > 5.0) return null
        return if (med - baselineLiters > thresholdLiters(tankLiters)) med else null
    }

    fun isStep(baselineLiters: Double?, stableLiters: Double, tankLiters: Double): Boolean =
        baselineLiters != null &&
            stableLiters - baselineLiters > thresholdLiters(tankLiters)

    const val RISE_WINDOW_MS = 180_000L

    /**
     * Primary rule (Roman): smoothed level rise >20% of tank within
     * ~3 minutes = refuel. Series is median-of-3 (light smoothing),
     * not the slow driving EMA. [timed] = (atMs, rawLiters) parked
     * samples; returns (lowLevel, highLevel). Slow drift/noise never
     * accumulates a >20% jump in 3 minutes.
     */
    fun detectRise(timed: List<Pair<Long, Double>>, tankLiters: Double): Pair<Double, Double>? {
        if (timed.size < 6) return null
        val high = stableLevel(timed.takeLast(3).map { it.second }) ?: return null
        val confirmAt = timed.last().first
        val lows = timed.dropLast(3).filter { confirmAt - it.first <= RISE_WINDOW_MS }
        if (lows.size < 3) return null
        var low: Double? = null; var lowAt = 0L
        for (i in 0..lows.size - 3) {
            val m = stableLevel(lows.subList(i, i + 3).map { it.second }) ?: continue
            if (low == null || m < low) { low = m; lowAt = lows[i + 2].first }
        }
        if (low == null || confirmAt - lowAt > RISE_WINDOW_MS) return null
        return if (high - low > thresholdLiters(tankLiters)) low to high else null
    }

    /** Refuel odometer estimate: next reading minus distance driven since. */
    fun estimateOdo(odoBefore: Double?, odoNext: Double?, drivenSinceKm: Double): Double? {
        if (odoNext == null) return odoBefore
        val est = odoNext - maxOf(0.0, drivenSinceKm)
        return if (odoBefore != null) maxOf(est, odoBefore) else est
    }

    /** Segment consumption L/100km; null when not meaningful. */
    fun segmentConsumption(liters: Double, kmSegment: Double): Double? =
        if (liters > 0 && kmSegment >= 20) liters / kmSegment * 100.0 else null

    fun median(values: List<Double>): Double? {
        if (values.isEmpty()) return null
        val sorted = values.sorted(); val mid = sorted.size / 2
        // True median: upper-median biased calibration up with 2-4 samples.
        return if (sorted.size % 2 == 1) sorted[mid]
               else (sorted[mid - 1] + sorted[mid]) / 2.0
    }

    /**
     * One calibration, derived from history (v1.6): median of
     * pumpLiters / gaugeDelta over the last up-to-5 refuels that
     * were ACTIVELY confirmed with pump liters (correction or manual
     * entry). Auto estimates never teach — the app must not learn
     * from its own guesses. The pump is ground truth; the gauge is
     * quantized to 0.5 L, so samples of >=15 L are preferred when
     * any exist (relative quantization error is far smaller).
     * [samplesNewestFirst] as stored. Returns (factor, samplesUsed)
     * or null when nothing can teach yet.
     */
    fun calibrationFactor(samplesNewestFirst: List<CalibSample>): Pair<Double, Int>? {
        val usable = samplesNewestFirst.filter {
            it.confirmed && it.pumpLiters > 0 &&
                it.levelBefore >= 0 && it.levelAfter > it.levelBefore + 1.0
        }
        if (usable.isEmpty()) return null
        // Filter implausible ratios BEFORE taking five, and prefer big
        // samples only when at least two exist (one old big sample must
        // not evict all fresh small ones).
        val plausible = usable.filter {
            it.pumpLiters / (it.levelAfter - it.levelBefore) in 0.5..2.0 }
        val big = plausible.filter { it.pumpLiters >= 15.0 }
        val pool = (if (big.size >= 2) big else plausible).take(5)
        val ratios = pool.map { it.pumpLiters / (it.levelAfter - it.levelBefore) }
        if (ratios.isEmpty()) return null
        val med = median(ratios) ?: return null
        return med.coerceIn(0.7, 1.4) to ratios.size
    }

    /** Price derivation: total paid is the source of truth. */
    fun totalFromPerLiter(pricePerLiter: Double, liters: Double): Double =
        if (pricePerLiter > 0 && liters > 0) pricePerLiter * liters else 0.0
    fun perLiterFromTotal(total: Double, liters: Double): Double =
        if (total > 0 && liters > 0) total / liters else 0.0

    /** Estimate display rounded to half a liter — no fake precision. */
    fun roundHalf(liters: Double): Double = round(liters * 2) / 2.0

    /**
     * "Km since refuel" derived from the odometer (v1.6) instead of
     * an accumulated counter with restore math: current odometer
     * minus the last refuel's odometer. Falls back to the counter
     * when the car exposes no odometer.
     */
    fun kmSinceRefuel(currentOdoKm: Double?, lastRefuelOdoKm: Double?,
                      fallbackCounterKm: Double): Double {
        if (currentOdoKm != null && lastRefuelOdoKm != null &&
            lastRefuelOdoKm > 0 && currentOdoKm >= lastRefuelOdoKm)
            return currentOdoKm - lastRefuelOdoKm
        return maxOf(0.0, fallbackCounterKm)
    }

    /** Segment km between two refuel records, derived, never stored-trusted. */
    fun segmentKm(newerOdoKm: Double, olderOdoKm: Double): Double? =
        if (newerOdoKm > 0 && olderOdoKm > 0 && newerOdoKm > olderOdoKm)
            newerOdoKm - olderOdoKm else null

    /**
     * Manual entry at the station closes the event: a detection
     * shortly after with a similar estimate is the same fill, not a
     * second refuel.
     */
    /**
     * Full vs partial (v1.8.2): a fill is full when the stable sender
     * reading after it reaches the sender-full reading, allowing
     * 1.0 sensor-liters of slack (0.5 L sender steps, slope, settling).
     * A partial fill to near-full can misclassify; the edit dialog's
     * מלא/חלקי toggle is the manual correction.
     */
    fun isFullFill(levelAfter: Double, sensorFullLiters: Double): Boolean =
        levelAfter > 0 && sensorFullLiters > 0 &&
            levelAfter >= sensorFullLiters - 1.0

    /**
     * Learn the sender-full reading from a full fill's stable level
     * after (v1.8.2), cautiously: only candidates within
     * [current-1.5, current+2.5] teach, and the stored value moves at
     * most 0.3 L toward the candidate per full fill, rounded to 0.1.
     * One sloped/noisy fill cannot jump the calibration; repeated
     * full fills converge. No user action needed.
     */
    fun learnFullReading(current: Double, stableAfter: Double): Double {
        if (current <= 0 || stableAfter <= 0) return current
        if (stableAfter < current - 1.5 || stableAfter > current + 2.5) return current
        val step = (stableAfter - current).coerceIn(-0.3, 0.3)
        return round((current + step) * 10) / 10.0
    }

    /**
     * True consumption, full-to-full (v1.8.2): pump liters of every
     * fill since the previous full fill — partials in between plus
     * the closing full — over the odometer distance between the two
     * full fills. [recordsNewestFirst] as stored. Only actively
     * confirmed pump liters count: an unconfirmed auto estimate in
     * the segment makes the result not-yet-true, so null until the
     * user corrects it. Null also before the second full fill,
     * under 50 km, or outside a plausible 5-25 L/100.
     */
    fun fullToFullConsumption(recordsNewestFirst: List<Refuel>): Double? {
        val fullIdx = recordsNewestFirst.indices.filter { recordsNewestFirst[it].full }
        if (fullIdx.size < 2) return null
        val close = fullIdx[0]; val open = fullIdx[1]
        val segment = recordsNewestFirst.subList(close, open)
        if (segment.any { !it.confirmed || it.liters <= 0 }) return null
        val km = segmentKm(recordsNewestFirst[close].odometerKm,
            recordsNewestFirst[open].odometerKm) ?: return null
        if (km < 50.0) return null
        val l100 = segment.sumOf { it.liters } / km * 100.0
        return if (l100 in 5.0..25.0) l100 else null
    }

    fun isSameFillAsManual(manualAtMs: Long, manualLiters: Double,
                           detectAtMs: Long, estLiters: Double): Boolean {
        if (manualAtMs <= 0 || manualLiters <= 0) return false
        if (detectAtMs - manualAtMs !in 0..2 * 3600_000L) return false
        return abs(estLiters - manualLiters) <= maxOf(3.0, manualLiters * 0.35)
    }
}

class RefuelStore(ctx: Context) {
    private val p = ctx.getSharedPreferences("refuel", Context.MODE_PRIVATE)

    var stableBaselineLiters: Double
        get() = p.getFloat("stableBaseline", -1f).toDouble()
        set(v) = p.edit().putFloat("stableBaseline", v.toFloat()).apply()
    var stableBaselineOdoKm: Double
        get() = p.getFloat("stableBaselineOdo", -1f).toDouble()
        set(v) = p.edit().putFloat("stableBaselineOdo", v.toFloat()).apply()
    var estimateFactor: Double
        get() = p.getFloat("estimateFactor", 1f).toDouble()
        set(v) = p.edit().putFloat("estimateFactor", v.toFloat()).apply()
    /** Samples behind the current factor, for one truthful status line. */
    var calibrationSamples: Int
        get() = p.getInt("calibrationSamples", 0)
        set(v) = p.edit().putInt("calibrationSamples", v).apply()
    /** After a manual reset, don't silently re-derive until the user
     *  calibrates explicitly or confirms a new refuel. */
    var calibrationSuppressed: Boolean
        get() = p.getBoolean("calibrationSuppressed", false)
        set(v) = p.edit().putBoolean("calibrationSuppressed", v).apply()
    /** Last price-field mode: true = total ₪ (default), false = per liter. */
    var priceModeTotal: Boolean
        get() = p.getBoolean("priceModeTotal", true)
        set(v) = p.edit().putBoolean("priceModeTotal", v).apply()
    var lastManualAtMs: Long
        get() = p.getLong("lastManualAt", 0L)
        set(v) = p.edit().putLong("lastManualAt", v).apply()
    var lastManualLiters: Double
        get() = p.getFloat("lastManualLiters", 0f).toDouble()
        set(v) = p.edit().putFloat("lastManualLiters", v.toFloat()).apply()

    fun resetCalibration() {
        estimateFactor = 1.0; calibrationSamples = 0; calibrationSuppressed = true
    }

    /** Legacy v1.5 pending snapshot (migration only). */
    fun legacyPendingJson(): String? = p.getString("pending", null)
    fun legacyLastAutoId(): Long = p.getLong("lastAutoId", -1L)
    fun clearLegacyPending() {
        p.edit().remove("pending").remove("lastAutoId")
            .remove("countersBeforeDist").remove("countersBeforeUsed")
            .remove("lastRefuelAtBefore").remove("errors").apply()
    }
}

object RefuelManager {
    const val NOTIF = 5
    const val ACTION_REJECT = "com.roman.obdcompanion.REFUEL_REJECT"
    const val EXTRA_REFUEL_ID = "refuel_id"

    // Parked samples for stable-level detection (service thread only).
    private val samples = mutableListOf<Double>()
    private val timedSamples = mutableListOf<Pair<Long, Double>>()
    private val earlySamples = mutableListOf<Double>()
    @Volatile private var sessionBaselineChecked = false
    @Volatile private var earlyChecked = false
    @Volatile private var notifyWhenStopped = false
    // Record created this session whose estimate may still be refined
    // at a stable stop shortly after (still filling / refuel-then-drive).
    @Volatile private var refineId: Long = -1L
    @Volatile private var refineCreatedAtMs: Long = 0L

    fun resetSession() {
        samples.clear(); timedSamples.clear(); earlySamples.clear()
        sessionBaselineChecked = false; earlyChecked = false
        notifyWhenStopped = false; refineId = -1L; refineCreatedAtMs = 0L
    }

    /**
     * v1.5 -> v1.6 migration, idempotent: a legacy pending snapshot
     * becomes (or is folded into) its ordinary record — nothing is
     * lost — then the pending state is deleted for good.
     */
    @Synchronized
    fun migrateLegacyPending(ctx: Context) {
        val store = RefuelStore(ctx)
        val raw = store.legacyPendingJson() ?: return
        try {
            val o = org.json.JSONObject(raw)
            val db = Store(ctx)
            val existingId = store.legacyLastAutoId()
            val existing = if (existingId >= 0) db.refuelById(existingId) else null
            if (existing != null) {
                if (existing.levelBefore < 0 || existing.levelAfter < 0) {
                    db.updateRefuel(existing.id, existing.liters, existing.pricePerLiter,
                        total = existing.totalCost,
                        levelAfter = o.optDouble("after", existing.levelAfter))
                }
            } else {
                val est = o.optDouble("est")
                if (est > 0) db.addRefuel(
                    o.optLong("at", System.currentTimeMillis()), est, 0.0,
                    if (o.has("odoRefuel")) o.optDouble("odoRefuel") else 0.0,
                    0.0, auto = true,
                    levelBefore = o.optDouble("before", -1.0),
                    levelAfter = o.optDouble("after", -1.0), confirmed = false)
            }
            // Never raise the baseline from a migrated/deleted record:
            // it can mask the next real refuel (review 1.6.3).
        } catch (_: Exception) { /* corrupt snapshot: record already in DB wins */ }
        store.clearLegacyPending()
    }

    /**
     * Feed one raw fuel reading. Detection only from stable parked
     * levels (or the early-candidate path); driving noise never
     * creates a record. Returns true when a record was created or
     * refined.
     */
    @Synchronized
    fun onFuelReading(ctx: Context, rawLiters: Double, speedKmh: Double?,
                      odometerKm: Double?): Boolean {
        val driving = speedKmh != null && speedKmh > 2.0
        val store = RefuelStore(ctx)
        val profile = Profile(ctx)
        // Refuel then immediate drive: first readings (even moving)
        // vs the pre-refuel stable baseline; record now, quiet
        // notification at the next stop, estimate refined then.
        if (!earlyChecked) {
            earlySamples += rawLiters
            val cand = RefuelLogic.earlyCandidate(
                store.stableBaselineLiters.takeIf { it >= 0 }, earlySamples,
                profile.tankLiters)
            if (cand != null) {
                earlyChecked = true
                val created = createRecord(ctx, store.stableBaselineLiters, cand,
                    odometerKm, between = true, notifyNow = !driving)
                if (driving && created) notifyWhenStopped = true
                return created
            }
            if (earlySamples.size >= 5) earlyChecked = true
        }
        if (driving) { samples.clear(); timedSamples.clear(); return false }
        samples += rawLiters
        if (samples.size > 6) samples.removeAt(0)
        val nowMs = System.currentTimeMillis()
        timedSamples += nowMs to rawLiters
        timedSamples.removeAll { nowMs - it.first > RefuelLogic.RISE_WINDOW_MS + 60_000L }
        val stable = RefuelLogic.stableLevel(samples) ?: return false
        if (notifyWhenStopped) {
            notifyWhenStopped = false
            // Same time/distance bounds as the other refine path: a
            // stop hours later is consumption, not a smaller refuel.
            val rec = if (refineId >= 0) Store(ctx).refuelById(refineId) else null
            if (rec != null && nowMs - refineCreatedAtMs <= 20 * 60_000L &&
                (odometerKm == null || rec.odometerKm <= 0 ||
                    odometerKm - rec.odometerKm <= 10.0))
                refineEstimate(ctx, stable, odometerKm)
            (rec ?: lastRecord(ctx))?.let { notify(ctx, it) }
        }
        // Still filling / first stable stop after detection: refine
        // the record itself, but only shortly after creation and
        // before real driving consumed fuel — a later lower level is
        // consumption, not a smaller refuel.
        if (refineId >= 0 && nowMs - refineCreatedAtMs <= 20 * 60_000L) {
            val rec = Store(ctx).refuelById(refineId)
            if (rec != null && !rec.confirmed && rec.levelBefore >= 0 &&
                stable - rec.levelBefore > RefuelLogic.thresholdLiters(profile.tankLiters) &&
                (odometerKm == null || rec.odometerKm <= 0 ||
                    odometerKm - rec.odometerKm <= 10.0)) {
                val changed = refineEstimate(ctx, stable, odometerKm)
                store.stableBaselineLiters = stable
                odometerKm?.let { store.stableBaselineOdoKm = it }
                if (changed) return true
            }
        }
        val baseline = store.stableBaselineLiters.takeIf { it >= 0 }
        val between = !sessionBaselineChecked
        sessionBaselineChecked = true
        val rise = RefuelLogic.detectRise(timedSamples, profile.tankLiters)
        val stepOk = rise != null ||
            (between && RefuelLogic.isStep(baseline, stable, profile.tankLiters))
        if (!stepOk) {
            // Track the parked baseline (also after a rejected step).
            store.stableBaselineLiters = stable
            odometerKm?.let { store.stableBaselineOdoKm = it }
            return false
        }
        return createRecord(ctx, rise?.first ?: baseline!!, stable, odometerKm,
            between, notifyNow = true)
    }

    /** Update the just-created record's estimate from a stable level. */
    @Synchronized
    private fun refineEstimate(ctx: Context, stableLevel: Double,
                               odometerKm: Double?): Boolean {
        if (refineId < 0) return false
        val db = Store(ctx)
        val rec = db.refuelById(refineId) ?: return false
        if (rec.confirmed || rec.levelBefore < 0) return false
        val est = (stableLevel - rec.levelBefore) * RefuelStore(ctx).estimateFactor
        if (est <= 0 || abs(est - rec.liters) < 0.25) return false
        val full = RefuelLogic.isFullFill(stableLevel, Profile(ctx).sensorFullLiters)
        db.updateRefuel(rec.id, est, rec.pricePerLiter, total = rec.totalCost,
            levelAfter = stableLevel, full = full)
        if (full) learnFull(ctx, stableLevel)
        LiveState.addLog("Refuel estimate refined: ~${"%.1f".format(est)}L")
        return true
    }

    @Synchronized
    private fun createRecord(ctx: Context, baseline: Double, levelAfter: Double,
                             odometerKm: Double?, between: Boolean,
                             notifyNow: Boolean): Boolean {
        val store = RefuelStore(ctx)
        val profile = Profile(ctx)
        val est = ((levelAfter - baseline) * store.estimateFactor)
            .coerceAtMost(profile.tankLiters * 1.2)
        if (est <= 0) return false
        // Manual entry at the station already recorded this fill.
        if (RefuelLogic.isSameFillAsManual(store.lastManualAtMs, store.lastManualLiters,
                System.currentTimeMillis(), est)) {
            store.stableBaselineLiters = levelAfter
            odometerKm?.let { store.stableBaselineOdoKm = it }
            LiveState.addLog("Refuel detection matched manual entry — no duplicate")
            return false
        }
        val driven = if (between) LiveState.sessionKm else 0.0
        val odo = RefuelLogic.estimateOdo(
            store.stableBaselineOdoKm.takeIf { it > 0 }, odometerKm, driven)
            ?: LiveState.odometerKm ?: profile.lastOdometerKm.takeIf { it > 0 } ?: 0.0
        val db = Store(ctx)
        val prev = db.refuels(1).firstOrNull()
        val kmPrev = prev?.let { RefuelLogic.segmentKm(odo, it.odometerKm) } ?: 0.0
        val full = RefuelLogic.isFullFill(levelAfter, profile.sensorFullLiters)
        val id = db.addRefuel(System.currentTimeMillis(), est, 0.0, odo, kmPrev,
            auto = true, levelBefore = baseline, levelAfter = levelAfter,
            confirmed = false, full = full)
        if (id < 0) { LiveState.addLog("Refuel record insert failed — step not consumed"); return false }
        store.stableBaselineLiters = levelAfter
        odometerKm?.let { store.stableBaselineOdoKm = it }
        profile.distSinceRefuelKm = 0.0 // fallback counter only; display derives from odo
        profile.lastRefuelAt = System.currentTimeMillis()
        if (full) learnFull(ctx, levelAfter)
        refineId = id; refineCreatedAtMs = System.currentTimeMillis()
        samples.clear(); timedSamples.clear()
        LiveState.addLog("Refuel recorded: ~${"%.1f".format(est)}L (between=$between)")
        if (notifyNow) db.refuelById(id)?.let { notify(ctx, it) }
        return true
    }

    fun lastRecord(ctx: Context): Refuel? = Store(ctx).refuels(1).firstOrNull()

    /** Slow sender-full learning from a full fill (see RefuelLogic). */
    private fun learnFull(ctx: Context, stableAfter: Double) {
        val profile = Profile(ctx)
        val learned = RefuelLogic.learnFullReading(profile.sensorFullLiters, stableAfter)
        if (learned != profile.sensorFullLiters) {
            profile.sensorFullLiters = learned
            LiveState.addLog("Sensor-full reading learned: $learned L")
        }
    }

    /**
     * Correct a record with pump liters (from notification, history,
     * or manual entry matching a fresh auto record). Actively
     * confirmed = teaches calibration. Total paid, when given, is
     * stored as the source of truth; price-per-liter is derived.
     */
    @Synchronized
    fun correctRecord(ctx: Context, id: Long, pumpLiters: Double, totalCost: Double,
                      full: Boolean? = null): Boolean {
        if (pumpLiters <= 0) return false
        val db = Store(ctx)
        val rec = db.refuelById(id) ?: return false
        val total = if (totalCost > 0) totalCost else rec.totalCost
        db.updateRefuel(id, pumpLiters,
            RefuelLogic.perLiterFromTotal(total, pumpLiters),
            total = total, confirmed = true, full = full)
        if ((full ?: rec.full) && rec.levelAfter > 0) learnFull(ctx, rec.levelAfter)
        if (refineId == id) refineId = -1L
        cancelNotification(ctx)
        recalibrate(ctx, force = true)
        return true
    }

    /** Delete a record ("לא תדלוק" or from history). Derived
     *  counters/segments follow automatically; baseline stays at the
     *  post-fill level so the same step is not re-detected. */
    @Synchronized
    fun deleteRecord(ctx: Context, id: Long) {
        val db = Store(ctx)
        val rec = db.refuelById(id) ?: return
        db.deleteRefuel(id)
        if (refineId == id) refineId = -1L
        // Baseline untouched on delete: raising it to a deleted
        // record's levelAfter masked the next refuel (review 1.6.3).
        cancelNotification(ctx)
        recalibrate(ctx, force = false)
    }

    /**
     * Manual entry ("תדלקתי"). If a fresh unconfirmed auto record is
     * clearly the same fill, it is corrected in place instead of
     * duplicated. Otherwise a confirmed manual record is created and
     * the event is closed: baseline moves to the current level and a
     * later detection of the same fill is suppressed.
     */
    @Synchronized
    fun manualEntry(ctx: Context, pumpLiters: Double, totalCost: Double,
                    full: Boolean = true): Long {
        val db = Store(ctx)
        val profile = Profile(ctx)
        val store = RefuelStore(ctx)
        val now = System.currentTimeMillis()
        val latest = db.refuels(1).firstOrNull()
        if (latest != null && latest.auto && !latest.confirmed &&
            now - latest.at <= 2 * 3600_000L &&
            abs(pumpLiters - latest.liters) <= maxOf(4.0, latest.liters * 0.4)) {
            correctRecord(ctx, latest.id, pumpLiters, totalCost, full = full)
            store.lastManualAtMs = now; store.lastManualLiters = pumpLiters
            return latest.id
        }
        val odo = LiveState.odometerKm ?: profile.lastOdometerKm.takeIf { it > 0 } ?: 0.0
        val levelNow = LiveState.fuelLitersRaw ?: profile.lastFuelLiters.takeIf { it >= 0 }
        // levelBefore only from a real pre-fill baseline; deriving it
        // from pumpLiters/factor taught calibration its own factor.
        val base = store.stableBaselineLiters
        val levelBefore = if (levelNow != null && base >= 0 && base < levelNow - 1.0)
            base else -1.0
        val kmPrev = latest?.let { RefuelLogic.segmentKm(odo, it.odometerKm) } ?: 0.0
        val id = db.addRefuel(now, pumpLiters,
            RefuelLogic.perLiterFromTotal(totalCost, pumpLiters), odo, kmPrev,
            auto = false, total = totalCost,
            levelBefore = levelBefore, levelAfter = levelNow ?: -1.0,
            confirmed = true, full = full)
        if (full && levelNow != null) learnFull(ctx, levelNow)
        if (levelNow != null) {
            store.stableBaselineLiters = levelNow
            if (odo > 0) store.stableBaselineOdoKm = odo
        }
        store.lastManualAtMs = now; store.lastManualLiters = pumpLiters
        profile.distSinceRefuelKm = 0.0
        profile.lastRefuelAt = now
        recalibrate(ctx, force = true)
        return id
    }

    /**
     * Re-derive the estimate factor from history. [force] after an
     * active confirmation or the explicit settings button; a plain
     * refresh respects a manual reset. Returns samples used, or -1
     * when nothing can teach yet.
     */
    @Synchronized
    fun recalibrate(ctx: Context, force: Boolean): Int {
        val store = RefuelStore(ctx)
        if (store.calibrationSuppressed && !force) return -1
        val samples = Store(ctx).refuels(50).map {
            CalibSample(it.liters, it.levelBefore, it.levelAfter, it.confirmed)
        }
        val result = RefuelLogic.calibrationFactor(samples)
        if (result == null) {
            // No teaching samples left (deleted): factor must not linger.
            if (force) { store.estimateFactor = 1.0; store.calibrationSamples = 0 }
            return -1
        }
        store.estimateFactor = result.first
        store.calibrationSamples = result.second
        store.calibrationSuppressed = false
        return result.second
    }

    /** One truthful status line — no manual-approval promises. */
    fun calibrationText(ctx: Context): String {
        val store = RefuelStore(ctx)
        val n = store.calibrationSamples
        return when {
            store.calibrationSuppressed ->
                "כיול הערכת תדלוק: אופס ידנית (מקדם 1.00)"
            n == 0 ->
                "כיול הערכת תדלוק: טרם כויל — תיקון ליטרים מהמשאבה ילמד אותו"
            else ->
                "כיול הערכת תדלוק: מקדם ${"%.2f".format(store.estimateFactor)} " +
                    "מ־$n תדלוקים מאושרים אחרונים"
        }
    }

    private fun notify(ctx: Context, rec: Refuel) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        // Quiet channel (v1.6). A new id because an existing channel's
        // importance cannot be lowered programmatically.
        try { nm.deleteNotificationChannel("refuel") } catch (_: Exception) {}
        nm.createNotificationChannel(NotificationChannel(
            "refuel_quiet", "תדלוקים", NotificationManager.IMPORTANCE_LOW).apply {
            description = "ידיעה שקטה על תדלוק שנרשם אוטומטית"
        })
        val open = PendingIntent.getActivity(ctx, 20,
            Intent(ctx, MainActivity::class.java)
                .putExtra("open_refuel", true)
                .putExtra(EXTRA_REFUEL_ID, rec.id)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val reject = PendingIntent.getBroadcast(ctx, 22,
            Intent(ctx, RefuelReceiver::class.java).setAction(ACTION_REJECT)
                .putExtra(EXTRA_REFUEL_ID, rec.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val estText = "%.1f".format(RefuelLogic.roundHalf(rec.liters))
        val b = NotificationCompat.Builder(ctx, "refuel_quiet")
            .setSmallIcon(R.drawable.ic_fuel)
            .setContentTitle("נרשם תדלוק של כ־$estText ליטר")
            .setContentText("נרשם אוטומטית כהערכה — אפשר לדחות או לתקן ליטרים מההיסטוריה")
            .setContentIntent(open).setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        b.addAction(0, "לא תדלוק", reject)
        b.addAction(0, "תקן ליטרים", open)
        try { nm.notify(NOTIF, b.build()) } catch (_: Exception) {}
    }

    fun cancelNotification(ctx: Context) {
        try { ctx.getSystemService(NotificationManager::class.java).cancel(NOTIF) }
        catch (_: Exception) {}
    }
}

class RefuelReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == RefuelManager.ACTION_REJECT) {
            val id = intent.getLongExtra(RefuelManager.EXTRA_REFUEL_ID, -1L)
            if (id >= 0) RefuelManager.deleteRecord(context, id)
        }
    }
}
