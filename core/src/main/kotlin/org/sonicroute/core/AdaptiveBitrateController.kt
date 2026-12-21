package org.sonicroute.core

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Thread-safe monotonic rate limiter for on-demand IDR/sync-frame requests (matches ADB VideoEncoderConfig.SyncRequestGate).
 */
class SyncRequestGate(private val minIntervalNs: Long = DEFAULT_MIN_INTERVAL_NS) {
    private var hasLastRequest = false
    private var lastRequestNs = 0L

    @Synchronized
    fun tryAcquire(nowNs: Long): Boolean {
        if (hasLastRequest && (nowNs - lastRequestNs) < minIntervalNs) {
            return false
        }
        hasLastRequest = true
        lastRequestNs = nowNs
        return true
    }

    @Synchronized
    fun reset() {
        hasLastRequest = false
        lastRequestNs = 0L
    }

    companion object {
        const val DEFAULT_MIN_INTERVAL_NS = 250_000_000L
    }
}

/**
 * Tracks monotonic stream PTS against wall-clock System.nanoTime() to compute non-negative frameAgeUs
 * while absorbing startup latency and guarding clock jumps (matches ADB VideoEncoderConfig.StreamClockTracker).
 */
class StreamClockTracker {
    private var initialized = false
    private var firstPtsUs = 0L
    private var firstSystemNs = 0L
    private var lastPtsUs = 0L

    fun reset() {
        initialized = false
        firstPtsUs = 0L
        firstSystemNs = 0L
        lastPtsUs = 0L
    }

    fun updateAndComputeFrameAgeUs(ptsUs: Long, writeStartNs: Long, nowNs: Long, isConfig: Boolean): Long {
        if (isConfig) return 0L
        if (!initialized || ptsUs < firstPtsUs || ptsUs < lastPtsUs - MAX_BACKWARD_PTS_JUMP_US) {
            initialized = true
            firstPtsUs = ptsUs
            firstSystemNs = writeStartNs
            lastPtsUs = ptsUs
            return max(0L, (nowNs - writeStartNs) / 1000L)
        }
        lastPtsUs = ptsUs
        val elapsedSystemUs = max(0L, (nowNs - firstSystemNs) / 1000L)
        val elapsedPtsUs = ptsUs - firstPtsUs
        val ageUs = elapsedSystemUs - elapsedPtsUs
        if (ageUs < 0L || ageUs > MAX_SANE_FRAME_AGE_US) {
            firstPtsUs = ptsUs
            firstSystemNs = nowNs
            return 0L
        }
        return ageUs
    }

    private companion object {
        const val MAX_BACKWARD_PTS_JUMP_US = 500_000L
        const val MAX_SANE_FRAME_AGE_US = 60_000_000L
    }
}

/**
 * Event-driven runtime adaptive video bitrate controller prioritizing low latency over queue buildup.
 * Ported directly from ADB AdaptiveBitrateController (WIFI_POLICY): O(1) arithmetic, zero threads,
 * and zero per-packet allocations.
 */
class AdaptiveBitrateController(val enabled: Boolean = true) {
    private var bitrateApplier: ((Int) -> Boolean)? = null
    private var baselineBitRateBps = 0
    private var minBitRateBps = 0
    private var maxBitRateBps = 0
    private var currentBitRateBps = 0
    private var effectiveFps = DEFAULT_FPS
    private var frameIntervalNs = 1_000_000_000.0 / DEFAULT_FPS
    private var frameIntervalMs = frameIntervalNs / 1_000_000.0

    private var dynamicSupported = false
    private var adjustmentCount = 0
    private var downshiftCount = 0
    private var upshiftCount = 0

    private var hasSample = false
    private var sampleCount = 0
    private var hasLastAdjust = false
    private var lastAdjustNs = 0L
    private var hasLowPressureStart = false
    private var lowPressureStartNs = 0L

    private var smoothedWriteRatio = 0.0
    private var smoothedWriteMs = 0.0
    private var smoothedFrameAgeMs = 0.0
    private var smoothedThroughputBps = 0.0

    @Synchronized
    fun resetSession(
        initialBitRateBps: Int,
        minSupportedBps: Int,
        maxSupportedBps: Int,
        effectiveFps: Float,
        applier: ((Int) -> Boolean)?
    ) {
        val safeMinSupported = max(1, minSupportedBps)
        val safeMaxSupported = if (maxSupportedBps > 0) max(safeMinSupported, maxSupportedBps) else Int.MAX_VALUE
        val clampedBaseline = initialBitRateBps.coerceAtLeast(1).coerceIn(safeMinSupported, safeMaxSupported)
        val policyFloor = max(MIN_FLOOR_BPS, (clampedBaseline * FLOOR_FACTOR).roundToInt())
        val effectiveFloor = max(safeMinSupported, policyFloor)

        baselineBitRateBps = clampedBaseline
        maxBitRateBps = clampedBaseline
        minBitRateBps = min(maxBitRateBps, effectiveFloor)
        currentBitRateBps = clampedBaseline

        this.effectiveFps = if (effectiveFps.isFinite() && effectiveFps > 0f) {
            effectiveFps.coerceIn(1f, 240f)
        } else {
            DEFAULT_FPS
        }
        frameIntervalNs = 1_000_000_000.0 / this.effectiveFps
        frameIntervalMs = frameIntervalNs / 1_000_000.0

        bitrateApplier = applier
        dynamicSupported = enabled && applier != null
        adjustmentCount = 0
        downshiftCount = 0
        upshiftCount = 0

        hasSample = false
        sampleCount = 0
        hasLastAdjust = false
        lastAdjustNs = 0L
        hasLowPressureStart = false
        lowPressureStartNs = 0L

        smoothedWriteRatio = 0.0
        smoothedWriteMs = 0.0
        smoothedFrameAgeMs = 0.0
        smoothedThroughputBps = clampedBaseline.toDouble()
    }

    @Synchronized
    fun onPacketSent(
        packetBytes: Int,
        writeDurationNs: Long,
        frameAgeUs: Long,
        isKeyFrame: Boolean,
        isConfig: Boolean,
        nowNs: Long
    ) {
        if (!enabled || !dynamicSupported || bitrateApplier == null || isConfig || packetBytes <= 0 || maxBitRateBps <= 0) {
            return
        }

        val safeWriteNs = max(0L, writeDurationNs)
        val safeFrameAgeUs = max(0L, frameAgeUs)
        val writeMs = safeWriteNs / 1_000_000.0
        val frameAgeMs = safeFrameAgeUs / 1_000.0
        val writeRatio = safeWriteNs / frameIntervalNs
        val clampedWriteRatio = min(writeRatio, 8.0)
        val writeBlocked = (writeRatio >= 0.40 && safeWriteNs >= 2_000_000L) || safeWriteNs >= 15_000_000L

        val observedThroughputBps = if (writeBlocked) {
            val rawBps = (packetBytes * 8.0 * 1_000_000_000.0) / max(1L, safeWriteNs)
            rawBps.coerceIn(100_000.0, maxBitRateBps * 2.0)
        } else {
            val nominalPacketBps = (packetBytes * 8.0 * 1_000_000_000.0) / max(1.0, frameIntervalNs)
            min(maxBitRateBps * 1.5, max(currentBitRateBps * 1.25, nominalPacketBps))
        }

        if (!hasSample) {
            hasSample = true
            sampleCount = 1
            if (isKeyFrame) {
                smoothedWriteRatio = min(clampedWriteRatio, 0.30)
                smoothedWriteMs = min(writeMs, 10.0)
                smoothedFrameAgeMs = min(frameAgeMs, 40.0)
                smoothedThroughputBps = currentBitRateBps.toDouble()
            } else {
                smoothedWriteRatio = clampedWriteRatio
                smoothedWriteMs = writeMs
                smoothedFrameAgeMs = frameAgeMs
                smoothedThroughputBps = observedThroughputBps
            }
        } else {
            sampleCount++
            val alpha = if (isKeyFrame) EWMA_ALPHA_KEYFRAME else EWMA_ALPHA_NORMAL
            smoothedWriteRatio += alpha * (clampedWriteRatio - smoothedWriteRatio)
            smoothedWriteMs += alpha * (writeMs - smoothedWriteMs)
            smoothedFrameAgeMs += alpha * (frameAgeMs - smoothedFrameAgeMs)
            val tpAlpha = if (writeBlocked) EWMA_ALPHA_THROUGHPUT_DOWN else EWMA_ALPHA_THROUGHPUT_UP
            smoothedThroughputBps += tpAlpha * (observedThroughputBps - smoothedThroughputBps)
        }

        val emergency = (safeWriteNs > EMERGENCY_WRITE_NS) || (frameAgeMs > EMERGENCY_FRAME_AGE_MS)
        val writeCongested = (smoothedWriteRatio >= HIGH_WRITE_RATIO && smoothedWriteMs >= HIGH_WRITE_RATIO_MIN_MS) ||
            smoothedWriteMs >= HIGH_WRITE_MS
        val highPressure = emergency ||
            (sampleCount >= MIN_SAMPLES_FOR_TREND && (writeCongested || smoothedFrameAgeMs >= HIGH_FRAME_AGE_MS))

        if (highPressure) {
            hasLowPressureStart = false
            if (currentBitRateBps <= minBitRateBps) return
            val cooldownNs = if (emergency) EMERGENCY_COOLDOWN_NS else NORMAL_DOWNSHIFT_COOLDOWN_NS
            if (hasLastAdjust && (nowNs - lastAdjustNs) < cooldownNs) return

            val factor = if (emergency) EMERGENCY_DOWNSHIFT_FACTOR else DOWNSHIFT_FACTOR
            val factorTarget = (currentBitRateBps * factor).roundToInt()
            var target = factorTarget
            if (writeCongested || safeWriteNs > EMERGENCY_WRITE_NS) {
                val throughputTarget = (smoothedThroughputBps * THROUGHPUT_SAFETY_SCALE).roundToLong()
                if (throughputTarget > 0L && throughputTarget < factorTarget) {
                    target = throughputTarget.toInt()
                }
            }
            val minStepTarget = (currentBitRateBps * MIN_STEP_FLOOR_FACTOR).roundToInt()
            target = max(target, minStepTarget)
            val minDelta = min(computeMinDeltaBps(currentBitRateBps), currentBitRateBps - factorTarget)
            tryApplyBitrate(target, nowNs, upshift = false, minDeltaBps = minDelta)
            return
        }

        val lowPressure = smoothedWriteRatio <= LOW_WRITE_RATIO &&
            smoothedWriteMs <= max(4.0, frameIntervalMs * LOW_WRITE_RATIO) &&
            smoothedFrameAgeMs <= LOW_FRAME_AGE_MS
        if (!lowPressure || currentBitRateBps >= maxBitRateBps) {
            if (!(isKeyFrame && hasLowPressureStart && currentBitRateBps < maxBitRateBps)) {
                hasLowPressureStart = false
            }
            return
        }

        if (!hasLowPressureStart || nowNs < lowPressureStartNs) {
            hasLowPressureStart = true
            lowPressureStartNs = nowNs
            return
        }

        if ((nowNs - lowPressureStartNs) >= UPSHIFT_STABILITY_WINDOW_NS &&
            (!hasLastAdjust || (nowNs - lastAdjustNs) >= UPSHIFT_STABILITY_WINDOW_NS)
        ) {
            val minDelta = computeMinDeltaBps(currentBitRateBps)
            val scaledTarget = (currentBitRateBps * UPSHIFT_FACTOR).roundToInt()
            val target = min(maxBitRateBps, max(currentBitRateBps + minDelta, scaledTarget))
            if (tryApplyBitrate(target, nowNs, upshift = true, minDeltaBps = minDelta)) {
                lowPressureStartNs = nowNs
            }
        }
    }

    private fun tryApplyBitrate(targetBitrate: Int, nowNs: Long, upshift: Boolean, minDeltaBps: Int): Boolean {
        val clamped = targetBitrate.coerceIn(minBitRateBps, maxBitRateBps)
        if (!shouldApplyBitrateDelta(currentBitRateBps, clamped, minBitRateBps, maxBitRateBps, minDeltaBps)) {
            return false
        }
        val accepted = try {
            bitrateApplier?.invoke(clamped) == true
        } catch (_: RuntimeException) {
            false
        }
        if (!accepted) {
            dynamicSupported = false
            return false
        }
        currentBitRateBps = clamped
        lastAdjustNs = nowNs
        hasLastAdjust = true
        adjustmentCount++
        if (upshift) upshiftCount++ else downshiftCount++
        return true
    }

    // Media and credit share an encoder on takeover. Never raise a rate already reduced by congestion.
    @Synchronized fun limitBitRate(ceiling: Int): Boolean {
        require(ceiling > 0)
        if (ceiling >= maxBitRateBps) return true
        maxBitRateBps = ceiling
        minBitRateBps = min(minBitRateBps, ceiling)
        if (currentBitRateBps <= ceiling) return true
        return tryApplyBitrate(ceiling, System.nanoTime(), upshift = false, minDeltaBps = 0)
    }

    @Synchronized fun currentBitRateBps(): Int = currentBitRateBps
    @Synchronized fun adjustmentCount(): Int = adjustmentCount
    @Synchronized fun downshiftCount(): Int = downshiftCount
    @Synchronized fun upshiftCount(): Int = upshiftCount

    companion object {
        private const val DEFAULT_FPS = 60.0f
        private const val MIN_DEADBAND_BPS = 100_000
        private const val DEADBAND_RATIO = 0.05f
        private const val MIN_SAMPLES_FOR_TREND = 3

        private const val EWMA_ALPHA_NORMAL = 0.30
        private const val EWMA_ALPHA_KEYFRAME = 0.14
        private const val EWMA_ALPHA_THROUGHPUT_DOWN = 0.32
        private const val EWMA_ALPHA_THROUGHPUT_UP = 0.15

        // ADB WIFI_POLICY tuning constants
        private const val FLOOR_FACTOR = 0.15
        private const val MIN_FLOOR_BPS = 400_000
        private const val DOWNSHIFT_FACTOR = 0.85
        private const val EMERGENCY_DOWNSHIFT_FACTOR = 0.75
        private const val THROUGHPUT_SAFETY_SCALE = 0.85
        private const val MIN_STEP_FLOOR_FACTOR = 0.60
        private const val UPSHIFT_FACTOR = 1.08
        private const val NORMAL_DOWNSHIFT_COOLDOWN_NS = 450_000_000L
        private const val EMERGENCY_COOLDOWN_NS = 200_000_000L
        private const val UPSHIFT_STABILITY_WINDOW_NS = 3_500_000_000L
        private const val HIGH_WRITE_RATIO = 0.42
        private const val HIGH_WRITE_RATIO_MIN_MS = 4.5
        private const val HIGH_WRITE_MS = 22.0
        private const val HIGH_FRAME_AGE_MS = 50.0
        private const val EMERGENCY_WRITE_NS = 90_000_000L
        private const val EMERGENCY_FRAME_AGE_MS = 90.0
        private const val LOW_WRITE_RATIO = 0.18
        private const val LOW_FRAME_AGE_MS = 24.0

        private fun computeMinDeltaBps(currentBps: Int): Int =
            max(MIN_DEADBAND_BPS, (currentBps * DEADBAND_RATIO).roundToInt())

        fun shouldApplyBitrateDelta(
            currentBps: Int,
            targetBps: Int,
            minBps: Int,
            maxBps: Int,
            minDeltaBps: Int = computeMinDeltaBps(currentBps)
        ): Boolean {
            if (targetBps == currentBps) return false
            if (targetBps == minBps || targetBps == maxBps) return true
            return kotlin.math.abs(targetBps - currentBps) >= minDeltaBps
        }
    }
}
