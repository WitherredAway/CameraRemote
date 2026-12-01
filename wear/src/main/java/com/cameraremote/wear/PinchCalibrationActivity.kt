package com.cameraremote.wear

import android.os.Bundle
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/** Manual double pinch calibration, opened from the help page. Nothing is saved until the user taps Save. */
class PinchCalibrationActivity : AppCompatActivity() {

    private companion object {
        const val TAG = "PinchCalibration"
        const val PINCH_TIMEOUT_MS = 45_000L
        const val MOVEMENT_MS = 20_000L
        private const val MOVEMENT_CHECKLIST =
            "\u2022 Open and close your fist\n" +
                "\u2022 Raise the watch to look at it, then lower it\n" +
                "\u2022 Turn your wrist\n" +
                "\u2022 Swing your arm like you're walking\n" +
                "\u2022 Point the watch at the phone\n" +
                "\u2022 Tap the watch case or strap, not the screen"
        const val TICK_MS = 1000L
        const val TEST_BUZZ_MS = 40L
        // Touching the screen or turning the bezel jolts the watch, so recording skips that long after
        const val INPUT_SUPPRESS_MS = 400L
        const val KEY_PINCH_SENSITIVITY = "pinch_sensitivity"
        const val WATCH_PREFS = "watch_settings"
    }

    private lateinit var tvStep: TextView
    private lateinit var tvTitle: TextView
    private lateinit var tvProgress: TextView
    private lateinit var tvInstructions: TextView
    private lateinit var btnPrimary: Button
    private lateinit var btnSecondary: Button
    private lateinit var feedbackGroup: View
    private lateinit var btnMissed: Button

    private val handler = Handler(Looper.getMainLooper())
    private var sensor: PinchSensor? = null
    private var detector: DoublePinchDetector? = null
    private var timer: CountDownTimer? = null

    private val pinches = mutableListOf<PinchCalibration.DoublePinch>()
    private val burst = mutableListOf<PinchPeak>()
    private val movement = mutableListOf<PinchPeak>()
    private var result: PinchCalibration.Result? = null
    private var inputQuietUntil = 0L

    // Try it answers, logged so false and missed pinches can tune the defaults
    private var unanswered: PinchCalibration.DoublePinch? = null
    private val falsePositives = mutableListOf<PinchCalibration.DoublePinch>()
    private val yesPinches = mutableListOf<PinchCalibration.DoublePinch>()
    private var missedCount = 0

    private val endBurst = Runnable { closeBurst() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_pinch_calibration)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        tvStep = findViewById(R.id.tvStep)
        tvTitle = findViewById(R.id.tvTitle)
        tvProgress = findViewById(R.id.tvProgress)
        tvInstructions = findViewById(R.id.tvInstructions)
        btnPrimary = findViewById(R.id.btnPrimary)
        btnSecondary = findViewById(R.id.btnSecondary)
        feedbackGroup = findViewById(R.id.feedbackGroup)
        btnMissed = findViewById(R.id.btnMissed)
        findViewById<Button>(R.id.btnYes).setOnClickListener { answer(true) }
        findViewById<Button>(R.id.btnNo).setOnClickListener { answer(false) }
        btnMissed.setOnClickListener { onMissed() }
        findViewById<ScrollView>(R.id.calibrationScrollView).requestFocus()
        showPinchIntro()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        onUserInput()
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        onUserInput()
        return super.dispatchGenericMotionEvent(ev)
    }

    private fun onUserInput() {
        inputQuietUntil = SystemClock.elapsedRealtime() + INPUT_SUPPRESS_MS
        detector?.suppress(INPUT_SUPPRESS_MS)
    }

    /** Drops peaks caused by touching the screen or turning the bezel. */
    private fun fromInput(peak: PinchPeak) = peak.timeMs < inputQuietUntil

    override fun onStop() {
        super.onStop()
        // Leaving throws the run away, so a half-finished calibration never gets saved
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopAll()
    }

    private fun show(step: String, title: String, instructions: String, primary: String?, onPrimary: () -> Unit = {},
                     secondary: String? = null, onSecondary: () -> Unit = {}) {
        tvStep.text = step
        tvTitle.text = title
        tvInstructions.text = instructions
        tvProgress.visibility = View.GONE
        feedbackGroup.visibility = View.GONE
        btnMissed.visibility = View.GONE
        btnPrimary.visibility = if (primary == null) View.GONE else View.VISIBLE
        btnPrimary.text = primary
        btnPrimary.setOnClickListener { onPrimary() }
        btnSecondary.visibility = if (secondary == null) View.GONE else View.VISIBLE
        btnSecondary.text = secondary
        btnSecondary.setOnClickListener { onSecondary() }
    }

    private fun showProgress(text: String) {
        tvProgress.visibility = View.VISIBLE
        tvProgress.text = text
    }

    // Step 1: double pinches

    private fun showPinchIntro() {
        stopAll()
        result = null
        show(
            "Step 1 of 3", "Double pinch 5 times",
            "1. Rest your arm so the watch is still, screen facing you.\n" +
                "2. With the watch hand, tap your thumb and index finger together twice, quick and firm, like a mouse double-click.\n" +
                "3. Wait about 2 seconds, then do the next one.\n\n" +
                "Tap Start, then begin. The count goes up after each double pinch.",
            "Start", ::startPinchRecording
        )
    }

    private fun startPinchRecording() {
        pinches.clear()
        burst.clear()
        show("Step 1 of 3", "Double pinch now", "Keep the watch still between double pinches.", null,
            secondary = "Cancel", onSecondary = ::finish)
        showProgress("0 / ${PinchCalibration.PINCHES_NEEDED}")
        val picker = PeakPicker(PinchCalibration.RECORD_FLOOR)
        startSensor { time, score, rotation ->
            val peak = picker.feed(time, score, rotation)?.takeUnless(::fromInput) ?: return@startSensor
            handler.post { onPinchPeak(peak) }
        }
        handler.postDelayed(::pinchTimedOut, PINCH_TIMEOUT_MS)
    }

    private fun onPinchPeak(peak: PinchPeak) {
        burst.add(peak)
        handler.removeCallbacks(endBurst)
        handler.postDelayed(endBurst, PinchCalibration.PAIR_END_MS)
    }

    private fun closeBurst() {
        val pair = PinchCalibration.pairOf(burst)
        Log.d(TAG, "burst: ${burst.size} peaks ${burst.joinToString { "%.2f/%.2f@%d".format(it.strength, it.rotation, it.timeMs) }}")
        burst.clear()
        if (pair == null) return
        pinches.add(pair)
        Log.d(TAG, "double pinch ${pinches.size}: ${pair.describe()}")
        showProgress("${pinches.size} / ${PinchCalibration.PINCHES_NEEDED}")
        if (pinches.size >= PinchCalibration.PINCHES_NEEDED) {
            stopAll()
            showMovementIntro()
        }
    }

    private fun pinchTimedOut() {
        stopAll()
        Log.d(TAG, "pinch step timed out with ${pinches.size} double pinches")
        show(
            "Step 1 of 3", "Only got ${pinches.size} of ${PinchCalibration.PINCHES_NEEDED}",
            "Some pinches were too soft to pick up. Try again with firmer taps, and keep the watch still between them.",
            "Try again", ::startPinchRecording, "Cancel", ::finish
        )
    }

    // Step 2: normal movement

    private fun showMovementIntro() {
        show(
            "Step 2 of 3", "Move normally, don't pinch",
            "For ${MOVEMENT_MS / 1000} seconds, without pinching, do each of these a few times:\n" +
                MOVEMENT_CHECKLIST + "\n\nTap Start, then begin.",
            "Start", ::startMovementRecording
        )
    }

    private fun startMovementRecording() {
        movement.clear()
        show("Step 2 of 3", "Keep moving, don't pinch", MOVEMENT_CHECKLIST, null, secondary = "Cancel", onSecondary = ::finish)
        val picker = PeakPicker(PinchCalibration.RECORD_FLOOR)
        startSensor { time, score, rotation ->
            val peak = picker.feed(time, score, rotation)?.takeUnless(::fromInput) ?: return@startSensor
            handler.post { movement.add(peak) }
        }
        timer = object : CountDownTimer(MOVEMENT_MS, TICK_MS) {
            override fun onTick(millisUntilFinished: Long) {
                showProgress(((millisUntilFinished + TICK_MS - 1) / TICK_MS).toString())
            }

            override fun onFinish() {
                stopAll()
                picker.flush()?.takeUnless(::fromInput)?.let { movement.add(it) }
                finishCalibration()
            }
        }.start()
    }

    // Step 3: result + try it

    private fun finishCalibration() {
        val calibrated = PinchCalibration.compute(pinches, movement)
        result = calibrated
        Log.d(
            TAG, "result: ${calibrated.profile.describe()} typicalPinch=${"%.2f".format(calibrated.typicalPinch)} " +
                "movementLevel=${"%.2f".format(calibrated.movementLevel)} movementPeaks=${movement.size} overlaps=${calibrated.overlaps}"
        )
        val verdict = if (calibrated.overlaps) {
            "Heads up: your normal movement got about as strong as your pinches, so it may misfire. Redo with firmer pinches, or save anyway.\n\n"
        } else ""
        show(
            "Step 3 of 3", "Try it",
            verdict + "Double pinch a few times, and move around like normal. Each time it buzzes, answer whether you really pinched. " +
                "Pinched and it didn't buzz? Tap Missed one. Each answer tunes it.\n\n" +
                "Happy with it? Tap Save. Still way off? Tap Redo.",
            "Save", ::save, "Redo", ::showPinchIntro
        )
        showProgress("0")
        btnMissed.visibility = View.VISIBLE
        unanswered = null
        falsePositives.clear()
        yesPinches.clear()
        detected = 0
        missedCount = 0
        startTest(calibrated.profile)
    }

    private var detected = 0

    private fun startTest(profile: PinchProfile) {
        detector?.stop()
        detector = DoublePinchDetector(this, profile, sensitivity()) { first, second ->
            handler.post { onTestPinch(PinchCalibration.DoublePinch(first, second)) }
        }.also { it.start() }
    }

    private fun sensitivity() = getSharedPreferences(WATCH_PREFS, MODE_PRIVATE).getInt(KEY_PINCH_SENSITIVITY, 0)

    private fun onTestPinch(pinch: PinchCalibration.DoublePinch) {
        unanswered?.let { Log.d(TAG, "try it: unanswered ${it.describe()}") }
        unanswered = pinch
        detected++
        showProgress(detected.toString())
        feedbackGroup.visibility = View.VISIBLE
        buzz()
    }

    private fun answer(wasPinch: Boolean) {
        val pinch = unanswered ?: return
        unanswered = null
        feedbackGroup.visibility = View.GONE
        val calibrated = result ?: return
        if (wasPinch) {
            yesPinches.add(pinch)
            Log.d(TAG, "try it: yes ${pinch.describe()}")
            return
        }
        falsePositives.add(pinch)
        val factor = PinchProfile.sensitivityFactor(sensitivity())
        retune("no ${pinch.describe()}", PinchCalibration.afterFalsePositive(calibrated.profile, pinch, pinches + yesPinches, factor))
    }

    private fun onMissed() {
        val calibrated = result ?: return
        missedCount++
        val recent = detector?.recentPeaks().orEmpty()
        Log.d(TAG, "try it: missed, recent peaks: ${recent.joinToString { "[${it.describe()} @${it.timeMs}]" }.ifEmpty { "none" }}")
        val strongestFalse = falsePositives.maxOfOrNull { it.weaker } ?: 0f
        val factor = PinchProfile.sensitivityFactor(sensitivity())
        retune("missed", PinchCalibration.afterMissed(calibrated.profile, strongestFalse, factor))
    }

    private fun retune(reason: String, profile: PinchProfile) {
        val calibrated = result ?: return
        Log.d(TAG, "try it: $reason -> ${profile.describe()} (was ${calibrated.profile.describe()})")
        result = calibrated.copy(profile = profile)
        startTest(profile)
        showProgress(detected.toString())
    }

    private fun save() {
        val profile = result?.profile ?: return
        PinchProfile.save(this, profile)
        Log.d(TAG, "saved: ${profile.describe()} tryIt: detected=$detected yes=${yesPinches.size} no=${falsePositives.size} missed=$missedCount")
        finish()
    }

    private fun buzz() {
        detector?.suppress(TEST_BUZZ_MS * 3, "test buzz")
        defaultVibrator()?.vibrate(VibrationEffect.createOneShot(TEST_BUZZ_MS, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    private fun startSensor(onSample: (Long, Float, Float) -> Unit) {
        sensor = PinchSensor(this, onSample).also { it.start() }
    }

    private fun stopAll() {
        sensor?.stop()
        sensor = null
        detector?.stop()
        detector = null
        timer?.cancel()
        timer = null
        handler.removeCallbacksAndMessages(null)
    }
}
