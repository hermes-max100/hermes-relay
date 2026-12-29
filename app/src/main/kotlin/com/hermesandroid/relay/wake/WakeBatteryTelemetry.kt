package com.hermesandroid.relay.wake

import kotlin.math.roundToInt

/**
 * Diagnostics snapshot of on-device wake-word and follow-up listening battery
 * cost. Tracks active listening time, trigger/rejection counts, and measured
 * discharge rate (excluding charging intervals).
 */
data class WakeBatterySnapshot(
    val activeListeningMs: Long = 0L,
    val followUpListeningMs: Long = 0L,
    val wakeDetections: Int = 0,
    val voiceMatchRejections: Int = 0,
    val measuredDrainPercent: Float = 0f,
    val measuredDrainWindowMs: Long = 0L,
    val estimatedPercentPerHour: Float = 0f,
    val drainIsMeasured: Boolean = false,
    val lastBatteryPercent: Int = -1,
    val lastUpdatedMs: Long = 0L,
) {
    val totalListeningMs: Long get() = activeListeningMs + followUpListeningMs

    val activeListeningMinutes: Double get() = totalListeningMs / 60_000.0

    fun formatDiagnosticsSummary(): String {
        val minutes = (totalListeningMs / 60_000.0)
        val rateText = if (drainIsMeasured) {
            "%.2f%%/hr (measured)".format(estimatedPercentPerHour)
        } else if (totalListeningMs > 0L) {
            "%.2f%%/hr (estimated)".format(estimatedPercentPerHour)
        } else {
            "0.00%/hr (idle)"
        }
        return "Wake listening: %.1f min | rate: %s | wakes: %d | non-owner rejected: %d".format(
            minutes,
            rateText,
            wakeDetections,
            voiceMatchRejections,
        )
    }
}

/**
 * Pure-logic tracker for always-listening wake battery cost.
 *
 * Uses observed Android BatteryManager level drops during uncharged active
 * listening sessions when sufficient observation time exists, and labels
 * conservative baseline estimates clearly when battery readings are unavailable
 * or charging.
 */
class WakeBatteryTelemetryTracker(
    private val baselineEstimatedPercentPerHour: Float = DEFAULT_ESTIMATED_PERCENT_PER_HOUR,
) {
    private val lock = Any()
    private var activeListeningMs: Long = 0L
    private var followUpListeningMs: Long = 0L
    private var wakeDetections: Int = 0
    private var voiceMatchRejections: Int = 0
    private var measuredDrainPercent: Float = 0f
    private var measuredDrainWindowMs: Long = 0L
    private var lastBatteryPercent: Int = -1
    private var lastSampleTimestampMs: Long = 0L
    private var lastWasCharging: Boolean = false

    fun hydrate(
        persistedActiveMs: Long,
        persistedDrainPercent: Float,
    ) = synchronized(lock) {
        activeListeningMs = persistedActiveMs.coerceAtLeast(0L)
        measuredDrainPercent = persistedDrainPercent.coerceAtLeast(0f)
    }

    fun recordListeningSlice(
        elapsedMs: Long,
        isFollowUp: Boolean = false,
        batteryPercent: Int? = null,
        isCharging: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): WakeBatterySnapshot = synchronized(lock) {
        val safeElapsed = elapsedMs.coerceAtLeast(0L)
        if (isFollowUp) {
            followUpListeningMs += safeElapsed
        } else {
            activeListeningMs += safeElapsed
        }

        if (batteryPercent != null && batteryPercent in 0..100) {
            if (!isCharging &&
                !lastWasCharging &&
                lastBatteryPercent in 0..100 &&
                lastSampleTimestampMs > 0L &&
                nowMs > lastSampleTimestampMs
            ) {
                val deltaPct = (lastBatteryPercent - batteryPercent).coerceAtLeast(0)
                measuredDrainPercent += deltaPct.toFloat()
                measuredDrainWindowMs += (nowMs - lastSampleTimestampMs)
            }
            lastBatteryPercent = batteryPercent
            lastSampleTimestampMs = nowMs
            lastWasCharging = isCharging
        }
        snapshotLocked(nowMs)
    }

    fun recordWakeDetection(nowMs: Long = System.currentTimeMillis()): WakeBatterySnapshot =
        synchronized(lock) {
            wakeDetections += 1
            snapshotLocked(nowMs)
        }

    fun recordVoiceMatchRejection(nowMs: Long = System.currentTimeMillis()): WakeBatterySnapshot =
        synchronized(lock) {
            voiceMatchRejections += 1
            snapshotLocked(nowMs)
        }

    fun snapshot(nowMs: Long = System.currentTimeMillis()): WakeBatterySnapshot =
        synchronized(lock) { snapshotLocked(nowMs) }

    fun reset() = synchronized(lock) {
        activeListeningMs = 0L
        followUpListeningMs = 0L
        wakeDetections = 0
        voiceMatchRejections = 0
        measuredDrainPercent = 0f
        measuredDrainWindowMs = 0L
        lastBatteryPercent = -1
        lastSampleTimestampMs = 0L
        lastWasCharging = false
    }

    private fun snapshotLocked(nowMs: Long): WakeBatterySnapshot {
        val hasMeasuredWindow = measuredDrainWindowMs >= MIN_MEASURED_WINDOW_MS
        val ratePerHour = if (hasMeasuredWindow) {
            val hours = measuredDrainWindowMs / 3_600_000.0
            ((measuredDrainPercent / hours).toFloat() * 100f).roundToInt() / 100f
        } else if (activeListeningMs + followUpListeningMs > 0L) {
            baselineEstimatedPercentPerHour
        } else {
            0f
        }
        return WakeBatterySnapshot(
            activeListeningMs = activeListeningMs,
            followUpListeningMs = followUpListeningMs,
            wakeDetections = wakeDetections,
            voiceMatchRejections = voiceMatchRejections,
            measuredDrainPercent = measuredDrainPercent,
            measuredDrainWindowMs = measuredDrainWindowMs,
            estimatedPercentPerHour = ratePerHour.coerceAtLeast(0f),
            drainIsMeasured = hasMeasuredWindow,
            lastBatteryPercent = lastBatteryPercent,
            lastUpdatedMs = nowMs,
        )
    }

    companion object {
        /** Conservative on-device Zipformer-3.3M KWS estimate until real samples accumulate. */
        const val DEFAULT_ESTIMATED_PERCENT_PER_HOUR = 1.8f
        private const val MIN_MEASURED_WINDOW_MS = 10 * 60_000L
    }
}
