package com.custom.gmapsbridge.service

import com.custom.gmapsbridge.parser.TravelMode
import kotlin.math.abs

/**
 * Smooths noisy raw GPS speed readings (m/s) using a 3-sample median filter to reject
 * single-fix GPS spikes followed by an exponential moving average (EMA).
 */
class SpeedSmoother(
    private val emaAlpha: Double = 0.35
) {
    private val recentRaw = ArrayDeque<Double>(3)
    private var emaSpeedMps: Double? = null
    private var lastSampleTimeMs: Long = 0L
    private var consecutiveNearZero: Int = 0

    fun reset() {
        recentRaw.clear()
        emaSpeedMps = null
        lastSampleTimeMs = 0L
        consecutiveNearZero = 0
    }

    /**
     * Ingests a raw GPS speed sample (m/s) with optional horizontal accuracy (meters).
     * Returns the smoothed speed in m/s, or null if the fix was rejected as noise.
     */
    fun addSample(rawSpeedMps: Double, accuracyMeters: Float?, nowMs: Long): Double? {
        if (!rawSpeedMps.isFinite() || rawSpeedMps < 0.0 || rawSpeedMps > MAX_PLAUSIBLE_MPS) {
            return null
        }
        if (accuracyMeters != null && accuracyMeters > MAX_ACCEPTABLE_ACCURACY_M) {
            return null
        }

        // Reject physically implausible instantaneous acceleration spikes (> 12 m/s^2)
        val prevEma = emaSpeedMps
        if (prevEma != null && lastSampleTimeMs > 0L) {
            val dtSec = ((nowMs - lastSampleTimeMs) / 1000.0).coerceAtLeast(0.5)
            val accel = abs(rawSpeedMps - prevEma) / dtSec
            if (accel > MAX_ACCEL_MPS2 && abs(rawSpeedMps - prevEma) > 8.0) {
                return prevEma
            }
        }
        lastSampleTimeMs = nowMs

        if (recentRaw.size == 3) recentRaw.removeFirst()
        recentRaw.addLast(rawSpeedMps)

        val median = when (recentRaw.size) {
            1 -> recentRaw[0]
            2 -> (recentRaw[0] + recentRaw[1]) / 2.0
            else -> recentRaw.sorted()[1]
        }

        // Fast zero-snap after two consecutive near-zero raw fixes so speedometer doesn't lag at red lights
        if (rawSpeedMps < 0.7) {
            consecutiveNearZero++
            if (consecutiveNearZero >= 2) {
                emaSpeedMps = 0.0
                return 0.0
            }
        } else {
            consecutiveNearZero = 0
        }

        val next = if (prevEma == null) {
            median
        } else {
            emaAlpha * median + (1.0 - emaAlpha) * prevEma
        }
        emaSpeedMps = next
        return next
    }

    companion object {
        const val MAX_ACCEPTABLE_ACCURACY_M = 35f
        private const val MAX_PLAUSIBLE_MPS = 65.0 // ~145 mph
        private const val MAX_ACCEL_MPS2 = 12.0
    }
}

/**
 * Classifies [TravelMode] from sustained smoothed GPS speed over a rolling window,
 * preventing brief GPS drift or single spikes from misclassifying walking, cycling, or driving.
 */
class SpeedModeClassifier {

    private data class SpeedSample(val timeMs: Long, val speedMph: Double)

    private val window = ArrayDeque<SpeedSample>()
    private var currentMode: TravelMode = TravelMode.UNKNOWN

    fun getCurrentMode(): TravelMode = currentMode

    fun reset() {
        window.clear()
        currentMode = TravelMode.UNKNOWN
    }

    /**
     * Records a smoothed speed sample (in mph) at [nowMs] and returns the updated [TravelMode].
     */
    fun recordSpeedMph(speedMph: Double, nowMs: Long): TravelMode {
        if (!speedMph.isFinite() || speedMph < 0.0) return currentMode

        // Only record moving samples so pauses at crosswalks/red lights don't distort mode classification
        if (speedMph >= 1.5) {
            window.addLast(SpeedSample(nowMs, speedMph))
        }

        val cutoff = nowMs - WINDOW_MS
        while (window.isNotEmpty() && window.first().timeMs < cutoff) {
            window.removeFirst()
        }

        if (window.size < 5) return currentMode

        val spanMs = window.last().timeMs - window.first().timeMs
        val sorted = window.map { it.speedMph }.sorted()
        val median = sorted[sorted.size / 2]
        val p80 = sorted[((sorted.size - 1) * 0.8).toInt()]
        val maxSpeed = sorted.last()

        // 1. Driving: high speed (>= 28 mph) sustained >= 10s, or city driving (>= 18 mph) sustained >= 20s
        val fastDrivingSamples = window.filter { it.speedMph >= 28.0 }
        if (fastDrivingSamples.size >= 5 &&
            (fastDrivingSamples.last().timeMs - fastDrivingSamples.first().timeMs) >= FAST_DRIVE_CONFIRM_MS
        ) {
            currentMode = TravelMode.DRIVING
            return currentMode
        }

        val drivingSamples = window.filter { it.speedMph >= 18.0 }
        if (drivingSamples.size >= 8 &&
            (drivingSamples.last().timeMs - drivingSamples.first().timeMs) >= DRIVE_CONFIRM_MS &&
            p80 >= 18.0
        ) {
            currentMode = TravelMode.DRIVING
            return currentMode
        }

        // Once driving is confirmed for a trip, don't downgrade on slow traffic or parking lots
        if (currentMode == TravelMode.DRIVING) return currentMode

        // 2. Cycling: sustained 8..17.5 mph for >= 35s (avoids false positives in parking lots)
        val cyclingSamples = window.filter { it.speedMph in 8.0..17.5 }
        if (cyclingSamples.size >= 12 &&
            (cyclingSamples.last().timeMs - cyclingSamples.first().timeMs) >= CYCLE_CONFIRM_MS &&
            median in 8.0..17.0 &&
            p80 <= 18.0
        ) {
            currentMode = TravelMode.CYCLING
            return currentMode
        }

        if (currentMode == TravelMode.CYCLING) return currentMode

        // 3. Walking: sustained 1.8..5.5 mph for >= 45s with no car-speed bursts (avoids parking lot creep)
        val walkingSamples = window.filter { it.speedMph in 1.8..5.5 }
        if (walkingSamples.size >= 14 &&
            spanMs >= WALK_CONFIRM_MS &&
            (walkingSamples.last().timeMs - walkingSamples.first().timeMs) >= WALK_CONFIRM_MS &&
            median in 1.8..5.2 &&
            p80 <= 6.0 &&
            maxSpeed < 8.0
        ) {
            currentMode = TravelMode.WALKING
            return currentMode
        }

        return currentMode
    }

    companion object {
        private const val WINDOW_MS = 90_000L
        private const val FAST_DRIVE_CONFIRM_MS = 10_000L
        private const val DRIVE_CONFIRM_MS = 20_000L
        private const val CYCLE_CONFIRM_MS = 35_000L
        private const val WALK_CONFIRM_MS = 45_000L
    }
}
