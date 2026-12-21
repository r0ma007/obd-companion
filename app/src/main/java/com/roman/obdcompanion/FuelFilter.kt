package com.roman.obdcompanion

import kotlin.math.abs

/**
 * Smoothing for the displayed fuel level (v1.3.2).
 *
 * Cluster fuel is noisy while driving (~±2 L of slosh, quantized in
 * 0.5 L steps), so the raw percent jumped around on screen. A plain
 * moving average still lets a single spike pull the value and then
 * jump again when the spike leaves the window, so the filter is:
 *
 * 1. Median of the last [MEDIAN_WINDOW] raw readings — rejects
 *    single-reading spikes.
 * 2. Exponential moving average over the median, with a small alpha
 *    while driving (value barely moves) and a large alpha while
 *    parked (converges to the true level within a few readings).
 * 3. Fast snap while parked: if the median moved by more than
 *    [SNAP_LITERS] from the smoothed value and stayed there (the
 *    median already requires agreement), accept it immediately —
 *    a real refuel must not be smeared over minutes.
 *
 * The raw reading is kept separately (LiveState.fuelLitersRaw) for
 * diagnostics and future refuel detection; only the display and the
 * Home Assistant stable send use the smoothed value. Liters and
 * percent are always derived from the same smoothed liters.
 */
class FuelSmoother {
    private val window = ArrayDeque<Double>()

    /** Current smoothed liters, or null before the first reading. */
    var value: Double? = null
        private set

    fun reset() {
        window.clear()
        value = null
    }

    /**
     * Feed one raw reading; returns the smoothed liters to display.
     * [speedKmh] null (unknown) is treated as parked, matching the
     * Home Assistant stable-send convention.
     */
    fun onReading(rawLiters: Double, speedKmh: Double?): Double {
        // One NaN/absurd reading must not poison the display forever.
        if (!rawLiters.isFinite() || rawLiters < 0.0 || rawLiters > 300.0)
            return value ?: 0.0
        window.addLast(rawLiters)
        while (window.size > MEDIAN_WINDOW) window.removeFirst()
        val median = medianOf(window)
        val current = value
        if (current == null) {
            value = median
            return median
        }
        val parked = speedKmh == null || speedKmh <= PARKED_MAX_KMH
        val next = when {
            parked && abs(median - current) > SNAP_LITERS -> median
            else -> {
                val alpha = if (parked) ALPHA_PARKED else ALPHA_DRIVING
                current + alpha * (median - current)
            }
        }
        value = next
        return next
    }

    companion object {
        const val MEDIAN_WINDOW = 3
        const val ALPHA_DRIVING = 0.1
        const val ALPHA_PARKED = 0.5
        const val SNAP_LITERS = 3.0
        const val PARKED_MAX_KMH = 2.0

        fun medianOf(values: Collection<Double>): Double {
            val sorted = values.sorted()
            val mid = sorted.size / 2
            return if (sorted.size % 2 == 1) sorted[mid]
            else (sorted[mid - 1] + sorted[mid]) / 2.0
        }
    }
}
