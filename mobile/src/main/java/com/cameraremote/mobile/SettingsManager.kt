package com.cameraremote.mobile

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable

class SettingsManager(context: Context) {

    companion object {
        private const val TAG = "SettingsManager"
        private const val PREFS_NAME = "camera_remote_prefs"
        private const val WEARABLE_SETTINGS_PATH = "/camera_remote/settings"
        private const val KEY_TIMESTAMP = "timestamp"

        // Camera Control
        private const val KEY_AUTO_OPEN_CAMERA = "auto_open_camera"
        private const val KEY_CAMERA_LAUNCH_DELAY = "camera_launch_delay_ms"
        private const val KEY_BURST_COUNT = "burst_count"
        private const val KEY_SHUTTER_FALLBACK_ENABLED = "shutter_fallback_enabled"
        private const val KEY_SHUTTER_FALLBACK_POSITION = "shutter_fallback_position"
        private const val KEY_GESTURE_TAP_DURATION = "gesture_tap_duration_ms"
        private const val KEY_FLASH_SUBMENU_DELAY = "flash_submenu_delay_ms"

        // Watch
        private const val KEY_HAPTIC_DURATION = "haptic_duration_ms"
        private const val KEY_DEFAULT_TIMER_SECONDS = "default_timer_seconds"
        private const val KEY_VIBRATE_ON_COUNTDOWN = "vibrate_on_countdown"
        private const val KEY_PINCH_SHUTTER = "pinch_shutter_enabled"
        private const val KEY_PINCH_SENSITIVITY = "pinch_sensitivity"
        private const val KEY_PINCH_USES_TIMER = "pinch_uses_timer"

        // Default values
        private const val DEFAULT_CAMERA_LAUNCH_DELAY_MS = 1500
        private const val DEFAULT_BURST_COUNT = 10
        private const val DEFAULT_SHUTTER_FALLBACK_POSITION = 85
        private const val DEFAULT_GESTURE_TAP_DURATION_MS = 50
        private const val DEFAULT_FLASH_SUBMENU_DELAY_MS = 300
        private const val DEFAULT_HAPTIC_DURATION_MS = 30
        private const val DEFAULT_TIMER_SECONDS = 3
    }

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Pushes the watch's settings over the Wearable Data Layer. */
    fun syncToWatch() {
        try {
            val putReq = PutDataMapRequest.create(WEARABLE_SETTINGS_PATH).apply {
                dataMap.putInt(KEY_HAPTIC_DURATION, getHapticDurationMs())
                dataMap.putInt(KEY_DEFAULT_TIMER_SECONDS, getDefaultTimerSeconds())
                dataMap.putBoolean(KEY_VIBRATE_ON_COUNTDOWN, isVibrateOnCountdownEnabled())
                dataMap.putBoolean(KEY_PINCH_SHUTTER, isPinchShutterEnabled())
                dataMap.putInt(KEY_PINCH_SENSITIVITY, getPinchSensitivity())
                dataMap.putBoolean(KEY_PINCH_USES_TIMER, isPinchUsesTimer())
                dataMap.putLong(KEY_TIMESTAMP, System.currentTimeMillis())
            }
            Wearable.getDataClient(appContext)
                .putDataItem(putReq.asPutDataRequest().setUrgent())
                .addOnSuccessListener { Log.d(TAG, "Watch settings synced") }
                .addOnFailureListener { e -> Log.e(TAG, "Failed to sync watch settings", e) }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to sync watch settings", e)
        }
    }

    /** Every setting with its current value, defaults included, for debug logs. */
    fun describe(): Map<String, Any> = sortedMapOf(
        KEY_AUTO_OPEN_CAMERA to isAutoOpenCameraEnabled(),
        KEY_CAMERA_LAUNCH_DELAY to getCameraLaunchDelayMs(),
        KEY_BURST_COUNT to getBurstCount(),
        KEY_SHUTTER_FALLBACK_ENABLED to isShutterFallbackEnabled(),
        KEY_SHUTTER_FALLBACK_POSITION to getShutterFallbackPosition(),
        KEY_GESTURE_TAP_DURATION to getGestureTapDurationMs(),
        KEY_FLASH_SUBMENU_DELAY to getFlashSubmenuDelayMs(),
        KEY_HAPTIC_DURATION to getHapticDurationMs(),
        KEY_DEFAULT_TIMER_SECONDS to getDefaultTimerSeconds(),
        KEY_VIBRATE_ON_COUNTDOWN to isVibrateOnCountdownEnabled(),
        KEY_PINCH_SHUTTER to isPinchShutterEnabled(),
        KEY_PINCH_SENSITIVITY to getPinchSensitivity(),
        KEY_PINCH_USES_TIMER to isPinchUsesTimer()
    )

    // --- Auto-Open Camera ---

    fun isAutoOpenCameraEnabled(): Boolean = prefs.getBoolean(KEY_AUTO_OPEN_CAMERA, true)

    fun setAutoOpenCameraEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_OPEN_CAMERA, enabled).apply()
    }

    // --- Camera Launch Delay ---

    fun getCameraLaunchDelayMs(): Int = prefs.getInt(KEY_CAMERA_LAUNCH_DELAY, DEFAULT_CAMERA_LAUNCH_DELAY_MS)

    fun setCameraLaunchDelayMs(delayMs: Int) {
        prefs.edit().putInt(KEY_CAMERA_LAUNCH_DELAY, delayMs).apply()
    }

    // --- Burst Photo Count ---

    fun getBurstCount(): Int = prefs.getInt(KEY_BURST_COUNT, DEFAULT_BURST_COUNT)

    fun setBurstCount(count: Int) {
        prefs.edit().putInt(KEY_BURST_COUNT, count).apply()
    }

    // --- Shutter Fallback ---

    fun isShutterFallbackEnabled(): Boolean = prefs.getBoolean(KEY_SHUTTER_FALLBACK_ENABLED, true)

    fun setShutterFallbackEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SHUTTER_FALLBACK_ENABLED, enabled).apply()
    }

    // --- Shutter Fallback Position (percentage from top) ---

    fun getShutterFallbackPosition(): Int = prefs.getInt(KEY_SHUTTER_FALLBACK_POSITION, DEFAULT_SHUTTER_FALLBACK_POSITION)

    fun setShutterFallbackPosition(percent: Int) {
        prefs.edit().putInt(KEY_SHUTTER_FALLBACK_POSITION, percent).apply()
    }

    // --- Gesture Tap Duration ---

    fun getGestureTapDurationMs(): Int = prefs.getInt(KEY_GESTURE_TAP_DURATION, DEFAULT_GESTURE_TAP_DURATION_MS)

    fun setGestureTapDurationMs(durationMs: Int) {
        prefs.edit().putInt(KEY_GESTURE_TAP_DURATION, durationMs).apply()
    }

    // --- Flash Submenu Delay ---

    fun getFlashSubmenuDelayMs(): Int = prefs.getInt(KEY_FLASH_SUBMENU_DELAY, DEFAULT_FLASH_SUBMENU_DELAY_MS)

    fun setFlashSubmenuDelayMs(delayMs: Int) {
        prefs.edit().putInt(KEY_FLASH_SUBMENU_DELAY, delayMs).apply()
    }

    // --- Haptic Feedback Duration ---

    fun getHapticDurationMs(): Int = prefs.getInt(KEY_HAPTIC_DURATION, DEFAULT_HAPTIC_DURATION_MS)

    fun setHapticDurationMs(durationMs: Int) {
        prefs.edit().putInt(KEY_HAPTIC_DURATION, durationMs).apply()
    }

    // --- Default Timer ---

    fun getDefaultTimerSeconds(): Int = prefs.getInt(KEY_DEFAULT_TIMER_SECONDS, DEFAULT_TIMER_SECONDS)

    fun setDefaultTimerSeconds(seconds: Int) {
        prefs.edit().putInt(KEY_DEFAULT_TIMER_SECONDS, seconds).apply()
    }

    // --- Vibrate on Countdown ---

    fun isVibrateOnCountdownEnabled(): Boolean = prefs.getBoolean(KEY_VIBRATE_ON_COUNTDOWN, true)

    fun setVibrateOnCountdownEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_VIBRATE_ON_COUNTDOWN, enabled).apply()
    }

    // --- Double Pinch to Capture ---

    fun isPinchShutterEnabled(): Boolean = prefs.getBoolean(KEY_PINCH_SHUTTER, false)

    fun setPinchShutterEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PINCH_SHUTTER, enabled).apply()
    }

    fun getPinchSensitivity(): Int = prefs.getInt(KEY_PINCH_SENSITIVITY, 0)

    fun setPinchSensitivity(sensitivity: Int) {
        prefs.edit().putInt(KEY_PINCH_SENSITIVITY, sensitivity).apply()
    }

    /** A double pinch starts the timer (so a misfire can be cancelled) instead of firing the shutter. */
    fun isPinchUsesTimer(): Boolean = prefs.getBoolean(KEY_PINCH_USES_TIMER, true)

    fun setPinchUsesTimer(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PINCH_USES_TIMER, enabled).apply()
    }
}
