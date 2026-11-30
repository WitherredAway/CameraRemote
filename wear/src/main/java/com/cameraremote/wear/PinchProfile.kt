package com.cameraremote.wear

import android.content.Context
import android.util.Log

/**
 * How sharp a pinch has to be, how fast the wrist may turn during one, how far apart the two pinches
 * of a double pinch can land, and how long it has to be quiet around them.
 */
data class PinchProfile(
    val threshold: Float,
    val maxRotation: Float,
    val minGapMs: Long,
    val maxGapMs: Long,
    val quietMs: Long
) {

    fun describe() = "threshold=${"%.2f".format(threshold)} maxRotation=${"%.2f".format(maxRotation)} " +
        "gap=${minGapMs}-${maxGapMs}ms quiet=${quietMs}ms"

    companion object {
        // Built-in values for people who never calibrate. Placeholder until tuned from real calibration logs.
        val DEFAULT = PinchProfile(threshold = 1.6f, maxRotation = 1f, minGapMs = 120, maxGapMs = 800, quietMs = 150)

        const val SENSITIVITY_MIN = -2
        const val SENSITIVITY_MAX = 2
        private const val SENSITIVITY_STEP = 0.15f

        private const val PREFS_NAME = "pinch_profile"
        // Bumped when the signal changes, so profiles calibrated on the old one are dropped
        private const val KEY_THRESHOLD = "jerk_threshold"
        private const val KEY_MAX_ROTATION = "max_rotation"
        private const val KEY_MIN_GAP = "min_gap_ms"
        private const val KEY_MAX_GAP = "max_gap_ms"
        private const val KEY_QUIET = "quiet_ms"

        /** Higher sensitivity lowers the threshold, so softer pinches count. */
        fun sensitivityFactor(sensitivity: Int): Float =
            1f - SENSITIVITY_STEP * sensitivity.coerceIn(SENSITIVITY_MIN, SENSITIVITY_MAX)

        fun isCalibrated(context: Context) = prefs(context).contains(KEY_THRESHOLD)

        fun load(context: Context): PinchProfile {
            val prefs = prefs(context)
            if (!prefs.contains(KEY_THRESHOLD)) return DEFAULT
            return PinchProfile(
                threshold = prefs.getFloat(KEY_THRESHOLD, DEFAULT.threshold),
                maxRotation = prefs.getFloat(KEY_MAX_ROTATION, DEFAULT.maxRotation),
                minGapMs = prefs.getLong(KEY_MIN_GAP, DEFAULT.minGapMs),
                maxGapMs = prefs.getLong(KEY_MAX_GAP, DEFAULT.maxGapMs),
                quietMs = prefs.getLong(KEY_QUIET, DEFAULT.quietMs)
            )
        }

        fun save(context: Context, profile: PinchProfile) {
            prefs(context).edit()
                .putFloat(KEY_THRESHOLD, profile.threshold)
                .putFloat(KEY_MAX_ROTATION, profile.maxRotation)
                .putLong(KEY_MIN_GAP, profile.minGapMs)
                .putLong(KEY_MAX_GAP, profile.maxGapMs)
                .putLong(KEY_QUIET, profile.quietMs)
                .apply()
        }

        fun reset(context: Context) {
            Log.d("PinchCalibration", "reset to defaults: cleared ${load(context).describe()} now ${DEFAULT.describe()}")
            prefs(context).edit().clear().apply()
        }

        private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
}
