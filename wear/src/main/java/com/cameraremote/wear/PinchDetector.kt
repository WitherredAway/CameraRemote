package com.cameraremote.wear

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.util.Log
import kotlin.math.sqrt

/** A sharp "click" in the motion signal, e.g. thumb and finger tapping together. */
data class PinchPeak(val timeMs: Long, val strength: Float)

/**
 * Streams a motion score from the accelerometer + gyroscope: how sharply the watch jolts,
 * with slow arm movement filtered out by a high-pass on each axis.
 */
class PinchSensor(context: Context, private val onScore: (timeMs: Long, score: Float) -> Unit) : SensorEventListener {

    private val sensorManager = context.getSystemService(SensorManager::class.java)
    private val accelBaseline = FloatArray(3)
    private val gyroBaseline = FloatArray(3)
    private var accelPrimed = false
    private var gyroPrimed = false
    private var gyroScore = 0f

    fun start(): Boolean {
        val accel = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return false
        accelPrimed = false
        gyroPrimed = false
        gyroScore = 0f
        sensorManager.registerListener(this, accel, SensorManager.SENSOR_DELAY_FASTEST)
        sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST)
        }
        return true
    }

    fun stop() {
        sensorManager?.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                if (!accelPrimed) {
                    event.values.copyInto(accelBaseline, endIndex = 3)
                    accelPrimed = true
                    return
                }
                val accelScore = highPass(event.values, accelBaseline)
                onScore(SystemClock.elapsedRealtime(), accelScore + gyroScore * GYRO_WEIGHT)
            }
            Sensor.TYPE_GYROSCOPE -> {
                if (!gyroPrimed) {
                    event.values.copyInto(gyroBaseline, endIndex = 3)
                    gyroPrimed = true
                    return
                }
                gyroScore = highPass(event.values, gyroBaseline)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /** Magnitude of the sample minus a slowly following baseline, which tracks gravity and arm motion. */
    private fun highPass(values: FloatArray, baseline: FloatArray): Float {
        var sum = 0f
        for (i in 0 until 3) {
            baseline[i] += BASELINE_ALPHA * (values[i] - baseline[i])
            val d = values[i] - baseline[i]
            sum += d * d
        }
        return sqrt(sum)
    }

    private companion object {
        const val BASELINE_ALPHA = 0.15f
        const val GYRO_WEIGHT = 2f
    }
}

/** Turns the score stream into peaks: the highest point of each run above [floor]. A run gives one peak at most. */
class PeakPicker(var floor: Float) {
    private var peakTime = 0L
    private var peakStrength = 0f
    private var inPeak = false
    private var quietUntil = 0L
    // A long run (a wrist swing) must dip below the floor before it can count as another peak
    private var armed = true

    fun feed(timeMs: Long, score: Float): PinchPeak? {
        if (score < floor) armed = true
        if (timeMs < quietUntil || !armed) return null
        if (score >= floor) {
            if (!inPeak || score > peakStrength) {
                peakTime = timeMs
                peakStrength = score
            }
            inPeak = true
            if (timeMs - peakTime < MAX_PEAK_MS) return null
        } else if (!inPeak) {
            return null
        }
        inPeak = false
        armed = score < floor
        quietUntil = timeMs + REFRACTORY_MS
        return PinchPeak(peakTime, peakStrength)
    }

    private companion object {
        const val MAX_PEAK_MS = 60L
        const val REFRACTORY_MS = 50L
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
    private val sensor = PinchSensor(context, ::onScore)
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

    private fun onScore(timeMs: Long, score: Float) {
        val peak = picker.feed(timeMs, score) ?: return
        if (timeMs < ignoreUntil) return
        if (peak.strength < threshold) {
            Log.d(TAG, "near miss: strength=${"%.2f".format(peak.strength)} threshold=${"%.2f".format(threshold)}")
            return
        }
        val gap = lastPeak?.let { peak.timeMs - it.timeMs }
        if (gap != null && gap in profile.minGapMs..profile.maxGapMs) {
            Log.d(TAG, "double pinch: strength=${"%.2f".format(peak.strength)} gap=${gap}ms")
            lastPeak = null
            ignoreUntil = timeMs + LOCKOUT_MS
            onDoublePinch()
        } else {
            Log.d(TAG, "pinch: strength=${"%.2f".format(peak.strength)} gap=${gap?.let { "${it}ms" } ?: "-"}")
            lastPeak = peak
        }
    }

    private companion object {
        const val TAG = "PinchDetector"
        const val NEAR_MISS_FRACTION = 0.6f
        const val LOCKOUT_MS = 600L
    }
}
