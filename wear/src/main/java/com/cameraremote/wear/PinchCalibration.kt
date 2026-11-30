package com.cameraremote.wear

import kotlin.math.abs
import kotlin.math.roundToInt

/** Works out a [PinchProfile] from recorded double pinches and normal arm movement. */
object PinchCalibration {
    /** Low enough to catch soft pinches while recording, high enough to skip sensor noise. */
    const val RECORD_FLOOR = 0.5f
    const val PINCHES_NEEDED = 5
    /** A gap this long ends a double pinch while recording. */
    const val PAIR_END_MS = 700L

    private const val MARGIN = 1.2f
    /** Below this the threshold fires on sensor noise. */
    private const val THRESHOLD_FLOOR = 1f
    /** Where the threshold sits under your typical pinch: catch most, not every last ripple. */
    private const val TYPICAL_FRACTION = 0.6f
    private const val OVERLAP_FRACTION = 0.7f
    /** The other tap of a pair has to be at least this share of the stronger one, or it's a ripple. */
    private const val PAIR_STRENGTH_FRACTION = 0.35f
    private const val MOVEMENT_PERCENTILE = 0.9f
    private const val MIN_GAP_FLOOR_MS = 40L
    private const val ROTATION_MARGIN = 1.5f
    private const val MIN_MAX_ROTATION = 0.5f
    private const val MAX_GAP_CAP_MS = 800L
    private const val MIN_WINDOW_MS = 150L
    private const val MIN_GAP_FRACTION = 0.6f
    private const val MAX_GAP_FRACTION = 1.5f
    /** A "no" in try it waits this much longer for quiet around a double pinch, up to the cap. */
    private const val QUIET_STEP_MS = 50L
    private const val QUIET_CAP_MS = 300L
    /** A "missed one" in try it lowers the threshold by this much. */
    private const val MISSED_FACTOR = 0.85f

    data class DoublePinch(val first: PinchPeak, val second: PinchPeak) {
        val weaker get() = minOf(first.strength, second.strength)
        val gapMs get() = second.timeMs - first.timeMs
        fun describe() = "first=[${first.describe()}] second=[${second.describe()}] gap=${gapMs}ms"
    }

    data class Result(
        val profile: PinchProfile,
        /** Normal movement got about as strong as your pinches, so expect misfires. */
        val overlaps: Boolean,
        val typicalPinch: Float,
        val movementLevel: Float
    )

    /**
     * The two taps of a burst: its strongest peak, plus the strongest other peak that's a real tap
     * and not a ripple, in time order. Null if there's no second tap.
     */
    fun pairOf(burst: List<PinchPeak>): DoublePinch? {
        val strongest = burst.maxByOrNull { it.strength } ?: return null
        val other = burst
            .filter {
                it !== strongest && it.strength >= strongest.strength * PAIR_STRENGTH_FRACTION &&
                    abs(it.timeMs - strongest.timeMs) >= MIN_GAP_FLOOR_MS
            }
            .maxByOrNull { it.strength } ?: return null
        val (a, b) = listOf(strongest, other).sortedBy { it.timeMs }
        return DoublePinch(a, b)
    }

    fun compute(pinches: List<DoublePinch>, movement: List<PinchPeak>): Result {
        // Allow a bit more wrist rotation than any of your pinches had
        val maxRotation = maxOf(MIN_MAX_ROTATION, pinches.maxOf { maxOf(it.first.rotation, it.second.rotation) } * ROTATION_MARGIN)
        val typical = median(pinches.map { it.weaker })
        // Movement the rotation veto already throws away doesn't need the threshold to beat it
        val movementLevel = percentile(movement.filter { it.rotation <= maxRotation }.map { it.strength }, MOVEMENT_PERCENTILE)
        // Overlapping means the threshold can't clear movement while still catching most of your pinches
        val overlaps = movementLevel * MARGIN >= typical * OVERLAP_FRACTION
        // Sit between the two when they're apart, otherwise favour catching pinches
        val threshold = maxOf(
            THRESHOLD_FLOOR,
            if (overlaps) typical * OVERLAP_FRACTION else minOf(typical * TYPICAL_FRACTION, (typical + movementLevel) / 2)
                .coerceAtLeast(movementLevel * MARGIN)
                .coerceAtMost(typical * OVERLAP_FRACTION)
        )
        val minGap = maxOf(MIN_GAP_FLOOR_MS, (pinches.minOf { it.gapMs } * MIN_GAP_FRACTION).toLong())
        val maxGap = maxOf(minGap + MIN_WINDOW_MS, minOf(MAX_GAP_CAP_MS, (pinches.maxOf { it.gapMs } * MAX_GAP_FRACTION).toLong()))
        val profile = PinchProfile(threshold, maxRotation, minGap, maxGap, PinchProfile.DEFAULT.quietMs)
        return Result(profile, overlaps, typical, movementLevel)
    }

    /**
     * A "no" from try it: raise the threshold above that false double pinch, but never past most of your
     * typical pinch, and want a bit more quiet around the next one. [factor] is the sensitivity nudge.
     */
    fun afterFalsePositive(profile: PinchProfile, falsePinch: DoublePinch, typicalPinch: Float, factor: Float) =
        profile.copy(
            threshold = maxOf(profile.threshold, minOf(falsePinch.weaker * MARGIN / factor, typicalPinch * OVERLAP_FRACTION)),
            quietMs = minOf(QUIET_CAP_MS, profile.quietMs + QUIET_STEP_MS)
        )

    /** A "missed one" from try it: lower the threshold, but stay above the false pinches you said no to. */
    fun afterMissed(profile: PinchProfile, strongestFalse: Float, factor: Float) =
        profile.copy(
            threshold = maxOf(THRESHOLD_FLOOR, strongestFalse * MARGIN / factor, profile.threshold * MISSED_FACTOR)
                .coerceAtMost(profile.threshold)
        )

    private fun median(values: List<Float>) = percentile(values, 0.5f)

    private fun percentile(values: List<Float>, fraction: Float): Float {
        if (values.isEmpty()) return 0f
        val sorted = values.sorted()
        return sorted[((sorted.size - 1) * fraction).roundToInt()]
    }
}
