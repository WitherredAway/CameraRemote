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
data class PinchPeak(
    val timeMs: Long,
    val strength: Float,
    val rotation: Float = 0f,
    val durationMs: Long = 0,
    /** When the run above the floor ended, which is after [timeMs] for a long tap. */
    val endMs: Long = timeMs
) {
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
        val ok = sensorManager.registerListener(this, accel, SAMPLING_PERIOD_US)
        sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
            sensorManager.registerListener(this, it, SAMPLING_PERIOD_US)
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
        // 100Hz, what the thresholds were tuned at. Faster watches would only burn battery
        // and shift jerk per sample away from the defaults
        const val SAMPLING_PERIOD_US = 10_000
    }
}

/** Turns the score stream into peaks: the highest point of each run above [floor], once the run ends. */
class PeakPicker(var floor: Float) {
    private var peakTime = 0L
    private var peakStrength = 0f
    private var runStart = 0L
    private var runRotation = 0f
    private var lastTime = 0L
    /** A run is still going, so its peak hasn't been reported yet. */
    var inPeak = false
        private set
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
        return PinchPeak(peakTime, peakStrength, runRotation, lastTime - runStart, lastTime)
    }

    private companion object {
        const val REBOUND_MS = 60L
    }
}

/**
 * Decides which peaks make a double pinch: two taps inside the gap window, with nothing as strong
 * for [PinchProfile.quietMs] before the first or after the second. Movement makes clusters of peaks,
 * a double pinch is exactly two. Each tap rings with a weaker echo, and echoes don't count.
 * Shared by live detection and calibration's dry runs.
 */
class DoublePinchRule(
    private val profile: PinchProfile,
    val threshold: Float,
    private val log: (String) -> Unit = {},
    private val onDoublePinch: (first: PinchPeak, second: PinchPeak) -> Unit
) {
    private var first: PinchPeak? = null
    private var pending: Pair<PinchPeak, PinchPeak>? = null
    private var lastActivityMs = Long.MIN_VALUE / 2
    private var lastActivityStrength = 0f

    /** Call [tick] only between runs, so a third tap still in progress can reject a pending double. */
    fun feed(peak: PinchPeak) {
        if (peak.strength < threshold) {
            tick(peak.timeMs)
            log("near miss: ${peak.describe()} threshold=${"%.2f".format(threshold)}")
            return
        }
        val quietBefore = peak.timeMs - lastActivityMs >= profile.quietMs ||
            isEcho(lastActivityStrength, peak.strength)
        lastActivityMs = peak.timeMs
        lastActivityStrength = peak.strength
        if (peak.rotation > profile.maxRotation) {
            reject("wrist rotating (maxRotation=${"%.2f".format(profile.maxRotation)})", peak)
            return
        }
        pending?.let { (a, b) ->
            when {
                isEcho(peak.strength, minOf(a.strength, b.strength)) && peak.timeMs - b.timeMs <= b.durationMs + ECHO_MS ->
                    log("echo ignored: ${peak.describe()}")
                // The "second tap" was the first one's echo, and this is the real second tap
                isEcho(b.strength, a.strength) && peak.timeMs - a.timeMs <= profile.maxGapMs -> {
                    pending = a to peak
                    log("second tap, replacing echo: ${peak.describe()} gap=${peak.timeMs - a.timeMs}ms")
                }
                else -> reject("third tap right after a double", peak)
            }
            return
        }
        val prev = first
        val gap = prev?.let { peak.timeMs - it.timeMs }
        when {
            prev != null && gap!! < profile.minGapMs -> log("ignored, ${gap}ms after the first tap: ${peak.describe()}")
            prev != null && gap!! <= profile.maxGapMs -> {
                first = null
                pending = prev to peak
                log("second tap, waiting for quiet: ${peak.describe()} gap=${gap}ms")
            }
            quietBefore -> {
                first = peak
                log("first tap: ${peak.describe()}")
            }
            else -> reject("no quiet before it", peak)
        }
    }

    /** Fires a pending double pinch once the quiet after it has passed. */
    fun tick(timeMs: Long) {
        val (a, b) = pending ?: return
        // From the end of the second tap, so a long one can't eat into the quiet after it
        if (timeMs - b.endMs < profile.quietMs) return
        pending = null
        log("double pinch: gap=${b.timeMs - a.timeMs}ms")
        onDoublePinch(a, b)
    }

    fun reset() {
        first = null
        pending = null
    }

    private fun isEcho(strength: Float, of: Float) = strength < of * ECHO_FRACTION

    private fun reject(reason: String, peak: PinchPeak) {
        log("rejected, $reason: ${peak.describe()}")
        reset()
    }

    private companion object {
        /** A peak weaker than this share of a tap is that tap ringing, not a new one. */
        const val ECHO_FRACTION = 0.75f
        /** Echoes ring out within this long after a tap ends; anything later is new motion. */
        const val ECHO_MS = 150L
    }
}

/** Runs [DoublePinchRule] on the live sensor stream. */
class DoublePinchDetector(
    context: Context,
    private val profile: PinchProfile,
    sensitivity: Int,
    onDoublePinch: (first: PinchPeak, second: PinchPeak) -> Unit
) {
    val threshold = profile.threshold * PinchProfile.sensitivityFactor(sensitivity)
    private val picker = PeakPicker(threshold * NEAR_MISS_FRACTION)
    private val rule = DoublePinchRule(profile, threshold, { Log.d(TAG, it) }) { a, b ->
        blankAt = SystemClock.elapsedRealtime()
        blankCause = "double pinch"
        ignoreUntil = blankAt + LOCKOUT_MS
        onDoublePinch(a, b)
    }
    private val sensor = PinchSensor(context, ::onSample)
    private var ignoreUntil = 0L
    private var blankAt = 0L
    private var blankCause = ""
    private val recent = ArrayDeque<PinchPeak>()

    /** Peaks from the last few seconds, for logging what a missed pinch looked like. */
    fun recentPeaks(): List<PinchPeak> = synchronized(recent) { recent.toList() }

    fun start() {
        val ok = sensor.start()
        Log.d(TAG, "start: ok=$ok threshold=${"%.2f".format(threshold)} ${profile.describe()}")
    }

    fun stop() = sensor.stop()

    /** Ignores motion for a while and forgets a half-finished double, e.g. for a screen tap. */
    fun suppress(ms: Long, cause: String = "touch") {
        quiet(ms, cause)
        rule.reset()
    }

    /** Ignores motion during our own buzz or beep, but keeps a first tap from before it. */
    fun blank(ms: Long, cause: String) {
        quiet(ms, cause)
        Log.d(TAG, "quiet ${ms}ms for $cause")
    }

    private fun quiet(ms: Long, cause: String) {
        blankAt = SystemClock.elapsedRealtime()
        blankCause = cause
        ignoreUntil = maxOf(ignoreUntil, blankAt + ms)
    }

    private fun onSample(timeMs: Long, score: Float, rotation: Float) {
        // Tick before a new run starts, so motion beginning right after the quiet doesn't hold the double back
        val betweenRuns = !picker.inPeak
        val peak = picker.feed(timeMs, score, rotation)
        if (timeMs < ignoreUntil) {
            if (peak != null) {
                Log.d(TAG, "blanked ${timeMs - blankAt}ms after $blankCause (quiet ${ignoreUntil - blankAt}ms): ${peak.describe()}")
            }
            return
        }
        if (betweenRuns) rule.tick(timeMs)
        if (peak == null) return
        // Shows whether a quiet window ended too early for its buzz or beep
        if (timeMs - ignoreUntil < AFTER_QUIET_LOG_MS) {
            Log.d(TAG, "${timeMs - ignoreUntil}ms after $blankCause quiet ended: ${peak.describe()}")
        }
        synchronized(recent) {
            recent.addLast(peak)
            while (timeMs - recent.first().timeMs > RECENT_MS) recent.removeFirst()
        }
        rule.feed(peak)
    }

    private companion object {
        const val TAG = "PinchDetector"
        const val NEAR_MISS_FRACTION = 0.6f
        const val LOCKOUT_MS = 600L
        const val RECENT_MS = 3000L
        const val AFTER_QUIET_LOG_MS = 300L
    }
}
