package com.cameraremote.wear

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.util.Log
import kotlin.math.sqrt

/**
 * A sharp "click" in the motion signal, e.g. thumb and finger tapping together.
 * [rotation] is how fast the wrist was turning when it started, in rad/s.
 */
data class PinchPeak(val timeMs: Long, val strength: Float, val rotation: Float = 0f, val durationMs: Long = 0) {
    fun describe() = "strength=${"%.2f".format(strength)} rotation=${"%.2f".format(rotation)} duration=${durationMs}ms"
}

/**
 * Streams a jerk score from the accelerometer: how suddenly acceleration changes between samples.
 * Taps are sudden while arm swings are smooth, so swings score low even when they're big.
 * Alongside it streams how fast the wrist is turning, smoothed so a tap's own jolt barely moves it.
 */
class PinchSensor(
    context: Context,
    private val onSample: (timeMs: Long, score: Float, rotation: Float) -> Unit
) : SensorEventListener {

    private val sensorManager = context.getSystemService(SensorManager::class.java)
    private val lastAccel = FloatArray(3)
    private var accelPrimed = false
    private var rotation = 0f
    private var rateStartMs = 0L
    private var rateSamples = 0

    fun start(): Boolean {
        val accel = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return false
        accelPrimed = false
        rotation = 0f
        rateSamples = 0
        rateStartMs = SystemClock.elapsedRealtime()
        val ok = sensorManager.registerListener(this, accel, SensorManager.SENSOR_DELAY_FASTEST)
        sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST)
        }
        return ok
    }

    fun stop() {
        sensorManager?.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                val now = SystemClock.elapsedRealtime()
                logRate(now)
                if (!accelPrimed) {
                    event.values.copyInto(lastAccel, endIndex = 3)
                    accelPrimed = true
                    return
                }
                var sum = 0f
                for (i in 0 until 3) {
                    val d = event.values[i] - lastAccel[i]
                    sum += d * d
                    lastAccel[i] = event.values[i]
                }
                onSample(now, sqrt(sum), rotation)
            }
            Sensor.TYPE_GYROSCOPE -> {
                val v = event.values
                val speed = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
                rotation += ROTATION_ALPHA * (speed - rotation)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    // Jerk per sample depends on the sample rate, so log it next to the numbers it explains
    private fun logRate(now: Long) {
        if (rateSamples < 0) return
        rateSamples++
        if (now - rateStartMs >= RATE_WINDOW_MS) {
            Log.d(TAG, "accelerometer rate: ${rateSamples * 1000 / (now - rateStartMs)}Hz")
            rateSamples = -1
        }
    }

    private companion object {
        const val TAG = "PinchSensor"
        const val ROTATION_ALPHA = 0.05f
        const val RATE_WINDOW_MS = 2000L
    }
}

/** Turns the score stream into peaks: the highest point of each run above [floor], once the run ends. */
class PeakPicker(var floor: Float) {
    private var peakTime = 0L
    private var peakStrength = 0f
    private var runStart = 0L
    private var runRotation = 0f
    private var lastTime = 0L
    private var inPeak = false
    private var reboundUntil = 0L

    fun feed(timeMs: Long, score: Float, rotation: Float): PinchPeak? {
        // A tap rings for a moment after its peak; don't count that as a second pinch
        if (!inPeak && timeMs < reboundUntil) return null
        if (score >= floor) {
            if (!inPeak) {
                runStart = timeMs
                runRotation = rotation
                peakStrength = 0f
            }
            if (score > peakStrength) {
                peakTime = timeMs
                peakStrength = score
            }
            lastTime = timeMs
            inPeak = true
            return null
        }
        return flush()
    }

    /** The peak of a run that hasn't ended yet, e.g. when recording stops mid-motion. */
    fun flush(): PinchPeak? {
        if (!inPeak) return null
        inPeak = false
        reboundUntil = peakTime + REBOUND_MS
        return PinchPeak(peakTime, peakStrength, runRotation, lastTime - runStart)
    }

    private companion object {
        const val REBOUND_MS = 60L
    }
}

/** Fires [onDoublePinch] when two peaks above the profile's threshold land within its timing window. */
class DoublePinchDetector(
    context: Context,
    private val profile: PinchProfile,
    sensitivity: Int,
    private val onDoublePinch: () -> Unit
) {
    val threshold = profile.threshold * PinchProfile.sensitivityFactor(sensitivity)
    private val picker = PeakPicker(threshold * NEAR_MISS_FRACTION)
    private val sensor = PinchSensor(context, ::onSample)
    private var lastPeak: PinchPeak? = null
    private var ignoreUntil = 0L

    fun start() {
        val ok = sensor.start()
        Log.d(TAG, "start: ok=$ok threshold=${"%.2f".format(threshold)} ${profile.describe()}")
    }

    fun stop() = sensor.stop()

    /** Ignores motion for a while, e.g. our own vibration or a screen tap. */
    fun suppress(ms: Long) {
        ignoreUntil = maxOf(ignoreUntil, SystemClock.elapsedRealtime() + ms)
        lastPeak = null
    }

    private fun onSample(timeMs: Long, score: Float, rotation: Float) {
        val peak = picker.feed(timeMs, score, rotation) ?: return
        if (timeMs < ignoreUntil) return
        if (peak.strength < threshold) {
            Log.d(TAG, "near miss: ${peak.describe()} threshold=${"%.2f".format(threshold)}")
            return
        }
        if (peak.rotation > profile.maxRotation) {
            Log.d(TAG, "rejected, wrist rotating: ${peak.describe()} maxRotation=${"%.2f".format(profile.maxRotation)}")
            lastPeak = null
            return
        }
        val gap = lastPeak?.let { peak.timeMs - it.timeMs }
        if (gap != null && gap in profile.minGapMs..profile.maxGapMs) {
            Log.d(TAG, "double pinch: ${peak.describe()} gap=${gap}ms")
            lastPeak = null
            ignoreUntil = timeMs + LOCKOUT_MS
            onDoublePinch()
        } else {
            Log.d(TAG, "pinch: ${peak.describe()} gap=${gap?.let { "${it}ms" } ?: "-"}")
            lastPeak = peak
        }
    }

    private companion object {
        const val TAG = "PinchDetector"
        const val NEAR_MISS_FRACTION = 0.6f
        const val LOCKOUT_MS = 600L
    }
}
