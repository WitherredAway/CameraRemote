package com.cameraremote.wear

/** Works out a [PinchProfile] from recorded double pinches and normal arm movement. */
object PinchCalibration {
    /** Low enough to catch soft pinches while recording, high enough to skip sensor noise. */
    const val RECORD_FLOOR = 0.5f
    const val PINCHES_NEEDED = 5
    /** A gap this long ends a double pinch while recording. */
    const val PAIR_END_MS = 700L

    private const val MARGIN = 1.2f
    private const val OVERLAP_THRESHOLD_FRACTION = 0.9f
    private const val MIN_GAP_FLOOR_MS = 40L
    private const val ROTATION_MARGIN = 1.5f
    private const val MIN_MAX_ROTATION = 0.5f
    private const val MAX_GAP_CAP_MS = 800L
    private const val MIN_WINDOW_MS = 150L
    private const val MIN_GAP_FRACTION = 0.6f
    private const val MAX_GAP_FRACTION = 1.5f

    data class DoublePinch(val first: PinchPeak, val second: PinchPeak) {
        val weaker get() = minOf(first.strength, second.strength)
        val gapMs get() = second.timeMs - first.timeMs
    }

    data class Result(
        val profile: PinchProfile,
        /** Normal movement got about as strong as your pinches, so expect misfires. */
        val overlaps: Boolean,
        val weakestPinch: Float,
        val strongestMovement: Float
    )

    /** The strongest two peaks of a burst, in time order, or null if it was a single peak. */
    fun pairOf(burst: List<PinchPeak>): DoublePinch? {
        if (burst.size < 2) return null
        val (a, b) = burst.sortedByDescending { it.strength }.take(2).sortedBy { it.timeMs }
        return DoublePinch(a, b)
    }

    fun compute(pinches: List<DoublePinch>, movement: List<PinchPeak>): Result {
        val weakest = pinches.minOf { it.weaker }
        val strongestMovement = movement.maxOfOrNull { it.strength } ?: RECORD_FLOOR
        val overlaps = weakest <= strongestMovement * MARGIN
        // Sit between the two when they're apart; otherwise favour catching pinches
        val threshold = if (overlaps) weakest * OVERLAP_THRESHOLD_FRACTION else (weakest + strongestMovement) / 2
        val minGap = maxOf(MIN_GAP_FLOOR_MS, (pinches.minOf { it.gapMs } * MIN_GAP_FRACTION).toLong())
        val maxGap = maxOf(minGap + MIN_WINDOW_MS, minOf(MAX_GAP_CAP_MS, (pinches.maxOf { it.gapMs } * MAX_GAP_FRACTION).toLong()))
        // Allow a bit more wrist rotation than any of your pinches had
        val maxRotation = maxOf(MIN_MAX_ROTATION, pinches.maxOf { maxOf(it.first.rotation, it.second.rotation) } * ROTATION_MARGIN)
        val profile = PinchProfile(threshold, maxRotation, minGap, maxGap, PinchProfile.DEFAULT.quietMs)
        return Result(profile, overlaps, weakest, strongestMovement)
    }
}
