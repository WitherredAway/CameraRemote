package com.cameraremote.wear

import android.content.Context

/** How hard a pinch has to be and how far apart the two pinches of a double pinch can land. */
data class PinchProfile(val threshold: Float, val minGapMs: Long, val maxGapMs: Long) {

    fun describe() = "threshold=${"%.2f".format(threshold)} gap=${minGapMs}-${maxGapMs}ms"

    companion object {
        // Built-in values for people who never calibrate. Placeholder until tuned from real calibration logs.
        val DEFAULT = PinchProfile(threshold = 4f, minGapMs = 80, maxGapMs = 450)

        const val SENSITIVITY_MIN = -2
        const val SENSITIVITY_MAX = 2
        private const val SENSITIVITY_STEP = 0.15f

        private const val PREFS_NAME = "pinch_profile"
        private const val KEY_THRESHOLD = "threshold"
        private const val KEY_MIN_GAP = "min_gap_ms"
        private const val KEY_MAX_GAP = "max_gap_ms"

        /** Higher sensitivity lowers the threshold, so softer pinches count. */
        fun sensitivityFactor(sensitivity: Int): Float =
            1f - SENSITIVITY_STEP * sensitivity.coerceIn(SENSITIVITY_MIN, SENSITIVITY_MAX)

        fun isCalibrated(context: Context) = prefs(context).contains(KEY_THRESHOLD)

        fun load(context: Context): PinchProfile {
            val prefs = prefs(context)
            if (!prefs.contains(KEY_THRESHOLD)) return DEFAULT
            return PinchProfile(
                threshold = prefs.getFloat(KEY_THRESHOLD, DEFAULT.threshold),
                minGapMs = prefs.getLong(KEY_MIN_GAP, DEFAULT.minGapMs),
                maxGapMs = prefs.getLong(KEY_MAX_GAP, DEFAULT.maxGapMs)
            )
        }

        fun save(context: Context, profile: PinchProfile) {
            prefs(context).edit()
                .putFloat(KEY_THRESHOLD, profile.threshold)
                .putLong(KEY_MIN_GAP, profile.minGapMs)
                .putLong(KEY_MAX_GAP, profile.maxGapMs)
                .apply()
        }

        fun reset(context: Context) {
            prefs(context).edit().clear().apply()
        }

        private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
}
