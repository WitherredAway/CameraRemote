package com.cameraremote.wear

import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import androidx.appcompat.app.AppCompatActivity
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.children
import androidx.core.view.doOnLayout
import androidx.core.view.InputDeviceCompat
import androidx.core.view.MotionEventCompat
import com.cameraremote.wear.databinding.ActivityRemoteBinding
import com.google.android.gms.wearable.DataClient
import com.google.android.material.color.DynamicColors
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMap
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlin.math.max
import kotlin.math.min

class RemoteActivity : AppCompatActivity(), MessageClient.OnMessageReceivedListener, DataClient.OnDataChangedListener {

    companion object {
        private const val TAG = "RemoteActivity"

        // Defaults
        private const val DEFAULT_HAPTIC_DURATION_MS = 15

        // Timing
        private const val RECORDING_TIMER_INTERVAL_MS = 500L
        private const val HEARTBEAT_INTERVAL_MS = 30_000L
        private const val COUNTDOWN_TICK_MS = 1000L
        private const val MS_PER_SECOND = 1000L
        private const val SECONDS_PER_MINUTE = 60

        // Timer button cycle, 0 = off
        private val TIMER_OPTIONS = intArrayOf(0, 3, 5, 10)

        // SharedPreferences
        private const val PREFS_NAME = "watch_settings"
        private const val KEY_HAPTIC_DURATION = "haptic_duration_ms"
        private const val KEY_VIBRATE_COUNTDOWN = "vibrate_on_countdown"
        private const val KEY_BEEP_COUNTDOWN = "beep_on_countdown"
        private const val BEEP_TICK_MS = 120
        private const val BEEP_FIRE_MS = 600
        private const val KEY_PINCH_SHUTTER = "pinch_shutter_enabled"
        private const val KEY_PINCH_SENSITIVITY = "pinch_sensitivity"
        private const val KEY_PINCH_TOGGLED_AT = "pinch_toggled_at"
        private const val KEY_PINCH_PAUSES_RECORDING = "pinch_pauses_recording"
        private const val FIT_MARGIN_DP = 2
        private const val KEY_SETTINGS_TIMESTAMP = "timestamp"

        // Our own buzzes and screen taps jolt the watch too, so pinch detection skips them
        private const val PINCH_SUPPRESS_MS = 300L
        // Logged buzz shakes faded within ~180ms of the buzz starting
        private const val FEEDBACK_TAIL_MS = 200L
        private const val BUTTON_NAME_MS = 1500L
        private const val PAUSE = "Pause"
        private const val RESUME = "Resume"
        private const val SNAP_PHOTO = "Snap photo"
        private const val WHILE_RECORDING = "While recording"
        private const val PHONE_MODE_PREFIX = "mode_"
        private const val PHONE_FLASH_PREFIX = "phone_flash_"
        private val RECORDING_ENDED_STATUSES = setOf("camera_opened", "photo_mode", "gallery_opened")

        // Message/Data paths
        private const val PATH_COMMAND = "/camera_remote"
        private const val PATH_STATUS = "/camera_remote/status"
        private const val PATH_SETTINGS = "/camera_remote/settings"
        private const val PATH_PINCH = "/camera_remote/pinch"
        private const val PATH_PRESENCE = "/camera_remote/presence"
        private const val PATH_PREVIEW = "/camera_remote/preview"

        // Zoom
        private const val ZOOM_INTERVAL_MS = 200L

        // Same status again within this window updates the text without buzzing
        private const val STATUS_REPEAT_QUIET_MS = 2000L
        // Statuses that never buzz: camera_detected fires whenever the camera is opened on the phone
        private val QUIET_STATUSES = setOf("camera_detected")
        // Each capture is a new photo, so it always buzzes
        private val ALWAYS_BUZZ_STATUSES = setOf("captured")

        private val BURST_FAILED_STATUSES = setOf(
            "camera_not_open", "shutter_not_found", "capture_failed", "service_not_enabled",
            "no_camera_app", "camera_open_failed"
        )
    }

    private lateinit var binding: ActivityRemoteBinding
    private val scopeJob = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.IO + scopeJob)
    private var vibrator: Vibrator? = null
    private var messageClient: MessageClient? = null
    // Not saved, so the timer is off every time the app opens
    private var timerSeconds = 0
        set(value) {
            field = value
            updateTimerButton()
        }
    private var countdownTimer: CountDownTimer? = null
    private var isCountdownActive = false
        set(value) { field = value; updateShutterIcon() }
    private var hapticDurationMs = DEFAULT_HAPTIC_DURATION_MS.toLong()
    private var vibrateOnCountdown = true
    private var beepOnCountdown = true
    // Alarm stream at full volume so the countdown is loud, following the watch's alarm volume
    private val toneGenerator by lazy {
        runCatching { ToneGenerator(AudioManager.STREAM_ALARM, ToneGenerator.MAX_VOLUME) }
            .onFailure { Log.w(TAG, "Beep not available", it) }
            .getOrNull()
    }
    private var pinchShutterEnabled = false
        set(value) { field = value; updatePinchButton() }
    private var pinchSensitivity = 0
    private var pinchDetector: DoublePinchDetector? = null
    private var isActive = false
    private var captureCount = 0
    private var lastPreviewUri: String? = null
    private var lastStatus: String? = null
    private var lastStatusAt = 0L
    private var isRecording = false
    private var pinchPausesRecording = false
        set(value) {
            field = value
            if (!value) isPaused = false
            updateShutterIcon()
            runOnUiThread {
                updateBurstButton()
                updatePreviewButton()
            }
        }
    private var isPaused = false
        set(value) { field = value; runOnUiThread { updateBurstButton() } }
    private var pausedAt = 0L
    private var isVideoMode = false
        set(value) {
            field = value
            updateShutterIcon()
            runOnUiThread {
                updateBurstButton()
                updatePreviewButton()
            }
        }
    private var isBursting = false
        set(value) { field = value; updateShutterIcon() }
    // Not saved, so burst is off every time the app opens
    private var burstMode = false
        set(value) { field = value; updateBurstButton() }
    private var previewMode = false
        set(value) { field = value; updatePreviewButton() }
    // Only known from the phone's flash_on / flash_off replies, so it starts off
    private var flashOn = false
        set(value) { field = value; updateFlashButton() }
    private var wakeLock: PowerManager.WakeLock? = null
    private var recordingStartTime = 0L
    private val recordingTimerHandler = Handler(Looper.getMainLooper())
    private val recordingTimerRunnable = object : Runnable {
        override fun run() {
            if (isRecording && !isPaused) {
                val elapsed = (System.currentTimeMillis() - recordingStartTime) / MS_PER_SECOND
                val mins = elapsed / SECONDS_PER_MINUTE
                val secs = elapsed % SECONDS_PER_MINUTE
                binding.tvStatus.text = "\u25CF REC ${String.format("%02d:%02d", mins, secs)}"
                recordingTimerHandler.postDelayed(this, RECORDING_TIMER_INTERVAL_MS)
            }
        }
    }
    private val zoomQueue = mutableListOf<String>()
    private var isProcessingZoom = false
    private var lastZoomSentTime = 0L
    private val heartbeatHandler = Handler(Looper.getMainLooper())

    private val buttonNameHandler = Handler(Looper.getMainLooper())
    private var shownButtonName: String? = null
    private var statusBeforeButtonName: CharSequence = ""
    private val hideButtonName = Runnable {
        if (binding.tvStatus.text.toString() == shownButtonName) binding.tvStatus.text = statusBeforeButtonName
        shownButtonName = null
    }
    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            checkConnection()
            sendToPhone(PATH_PRESENCE, "open")
            heartbeatHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(savedInstanceState)
        Log.d(TAG, "onCreate started")
        binding = ActivityRemoteBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.doOnLayout { fitToScreen() }

        // Apply Material You dynamic color to background only
        applyDynamicBackground()

        vibrator = try {
            defaultVibrator()
        } catch (e: Exception) {
            Log.w(TAG, "Vibrator not available", e)
            null
        }

        messageClient = try {
            Wearable.getMessageClient(this)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get MessageClient", e)
            null
        }
        Log.d(TAG, "MessageClient initialized: ${messageClient != null}")

        wakeLock = try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CameraRemote::WakeLock")
        } catch (e: Exception) {
            Log.w(TAG, "WakeLock not available", e)
            null
        }

        // Keep screen on while app is open
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Back button acts as shutter
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                Log.d(TAG, "Back pressed -> shutter")
                triggerShutter()
            }
        })

        setupButtons()
        Log.d(TAG, "onCreate completed")
    }

    /** Shutter shows a red dot in video mode, a red square while recording, and turns red with a × while it cancels. */
    private fun updateShutterIcon() = runOnUiThread {
        val cancels = isCountdownActive || isBursting
        binding.btnCapture.setBackgroundResource(if (cancels) R.drawable.bg_btn_shutter_cancel else R.drawable.bg_btn_shutter)
        binding.btnCapture.setImageResource(
            when {
                cancels -> R.drawable.ic_shutter_cancel
                isRecording -> R.drawable.ic_shutter_stop
                isVideoMode -> R.drawable.ic_shutter_record
                else -> 0
            }
        )
        binding.btnCapture.contentDescription = if (cancels) "Cancel" else "Capture"
    }

    private fun cancelBurst() {
        isBursting = false
        sendCommand("cancel_burst")
    }

    private fun updateBurstButton() {
        if (!::binding.isInitialized) return
        // In video the burst slot pauses and resumes the recording
        if (isVideoMode) {
            showWhileRecording(
                binding.btnBurstTimer, R.drawable.bg_btn_white, R.drawable.bg_btn_disabled,
                if (isPaused) R.drawable.ic_play else R.drawable.ic_pause,
                if (isPaused) getColor(R.color.shutter_record) else null,
                if (isPaused) RESUME else PAUSE,
            )
            return
        }
        binding.btnBurstTimer.setImageResource(R.drawable.ic_burst)
        showToggle(binding.btnBurstTimer, burstMode, R.drawable.bg_btn_burst)
        binding.btnBurstTimer.contentDescription = if (burstMode) "Burst on" else "Burst off"
    }

    private fun updateTimerButton() {
        if (!::binding.isInitialized) return
        val on = timerSeconds > 0
        showToggle(binding.btnTimer, on, R.drawable.bg_btn_timer)
        binding.timerBadge.text = timerSeconds.toString()
        binding.timerBadge.visibility = if (on) View.VISIBLE else View.GONE
        binding.btnTimer.contentDescription = if (on) "Timer ${timerSeconds}s" else "Timer off"
    }

    private fun updatePreviewButton() {
        if (!::binding.isInitialized) return
        // In video the preview slot is a mini shutter for stills mid-recording
        if (isVideoMode) {
            showWhileRecording(binding.btnPreview, R.drawable.bg_btn_shutter, R.drawable.bg_btn_shutter_disabled, null, null, SNAP_PHOTO)
            return
        }
        binding.btnPreview.setImageResource(R.drawable.ic_preview)
        showToggle(binding.btnPreview, previewMode, R.drawable.bg_btn_preview)
        binding.btnPreview.contentDescription = if (previewMode) "Preview on" else "Preview off"
    }

    private fun updateFlashButton() = runOnUiThread {
        showToggle(binding.btnFlash, flashOn, R.drawable.bg_btn_flash)
        binding.btnFlash.contentDescription = if (flashOn) "Flash on" else "Flash off"
    }

    /** Mode buttons are gray when off and their own color when on. */
    private fun showToggle(button: ImageButton, on: Boolean, onBackground: Int) {
        button.setBackgroundResource(if (on) onBackground else R.drawable.bg_btn_off)
        button.clearColorFilter()
    }

    /** Video's snap and pause buttons only work mid-recording, so they're dark gray until then. */
    /** [iconColor] null keeps the layout's black tint. */
    private fun showWhileRecording(
        button: ImageButton, background: Int, idleBackground: Int, icon: Int?, iconColor: Int?, name: String,
    ) {
        button.setBackgroundResource(if (isRecording) background else idleBackground)
        if (icon == null) button.setImageDrawable(null) else button.setImageResource(icon)
        val color = if (isRecording) iconColor else getColor(R.color.icon_disabled)
        if (color == null) button.clearColorFilter() else button.setColorFilter(color)
        button.contentDescription = if (isRecording) name else "$name, ${WHILE_RECORDING.lowercase()}"
    }

    private fun tapWhileRecording(command: String) {
        vibrate()
        if (isRecording) sendCommand(command) else binding.tvStatus.text = WHILE_RECORDING
    }

    /** Freezes the rec timer while paused, and carries on from the same time after. */
    private fun followPause(paused: Boolean) = runOnUiThread {
        if (paused == isPaused || !isRecording) return@runOnUiThread
        val now = System.currentTimeMillis()
        if (paused) {
            pausedAt = now
            recordingTimerHandler.removeCallbacks(recordingTimerRunnable)
            binding.tvStatus.text = formatStatus("recording_paused")
        } else {
            recordingStartTime += now - pausedAt
            recordingTimerHandler.post(recordingTimerRunnable)
        }
        isPaused = paused
    }


    /** The one shutter path for the button, the back button and double pinch. */
    private fun triggerShutter() {
        Log.d(TAG, "Shutter: timer=${timerSeconds}s burst=$burstMode preview=$previewMode video=$isVideoMode " +
            "recording=$isRecording counting=$isCountdownActive bursting=$isBursting")
        vibrate()
        when {
            isCountdownActive -> cancelCountdown()
            isBursting -> cancelBurst()
            // Stopping a recording never waits for the timer
            isRecording || timerSeconds == 0 -> fireShutter()
            else -> startCountdown()
        }
    }

    /** Burst and preview are ignored in video mode, where the shutter starts or stops recording. */
    private fun fireShutter() {
        when {
            isVideoMode -> sendCommand("capture")
            burstMode -> {
                isBursting = true
                sendCommand("burst_capture")
            }
            previewMode -> sendCommand("preview_capture")
            else -> sendCommand("capture")
        }
    }

    private fun loadSyncedSettings() {
        // Load from local cache first
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        hapticDurationMs = prefs.getInt(KEY_HAPTIC_DURATION, DEFAULT_HAPTIC_DURATION_MS).toLong()
        vibrateOnCountdown = prefs.getBoolean(KEY_VIBRATE_COUNTDOWN, true)
        beepOnCountdown = prefs.getBoolean(KEY_BEEP_COUNTDOWN, true)
        pinchShutterEnabled = prefs.getBoolean(KEY_PINCH_SHUTTER, false)
        pinchSensitivity = prefs.getInt(KEY_PINCH_SENSITIVITY, 0)
        pinchPausesRecording = prefs.getBoolean(KEY_PINCH_PAUSES_RECORDING, false)
        updatePinchDetector()

        // Then try to load latest from DataClient
        try {
            Wearable.getDataClient(this).getDataItems()
                .addOnSuccessListener { dataItems ->
                    for (item in dataItems) {
                        if (item.uri.path == PATH_SETTINGS) {
                            applySyncedSettings(DataMapItem.fromDataItem(item).dataMap, "Loaded settings")
                        }
                    }
                    dataItems.release()
                }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load synced settings", e)
        }
    }

    private fun applySyncedSettings(dataMap: DataMap, source: String) {
        hapticDurationMs = dataMap.getInt(KEY_HAPTIC_DURATION, DEFAULT_HAPTIC_DURATION_MS).toLong()
        vibrateOnCountdown = dataMap.getBoolean(KEY_VIBRATE_COUNTDOWN, true)
        beepOnCountdown = dataMap.getBoolean(KEY_BEEP_COUNTDOWN, true)
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        // A toggle made here while the phone was away is newer than the phone's copy, so keep it and resend
        val keepLocalPinch = dataMap.getLong(KEY_SETTINGS_TIMESTAMP, 0) < prefs.getLong(KEY_PINCH_TOGGLED_AT, 0)
        val syncedPinch = if (keepLocalPinch) pinchShutterEnabled else dataMap.getBoolean(KEY_PINCH_SHUTTER, false)
        val pinchChanged = pinchShutterEnabled != syncedPinch ||
            pinchSensitivity != dataMap.getInt(KEY_PINCH_SENSITIVITY, 0)
        pinchShutterEnabled = syncedPinch
        pinchSensitivity = dataMap.getInt(KEY_PINCH_SENSITIVITY, 0)
        pinchPausesRecording = dataMap.getBoolean(KEY_PINCH_PAUSES_RECORDING, false)
        saveSettingsLocally()
        Log.d(TAG, "$source: haptic=${hapticDurationMs}ms, vibrateCountdown=$vibrateOnCountdown, beepCountdown=$beepOnCountdown, " +
            "pinch=$pinchShutterEnabled${if (keepLocalPinch) " (newer on watch)" else ""}, pinchSensitivity=$pinchSensitivity, pinchPausesRecording=$pinchPausesRecording")
        if (pinchChanged) updatePinchDetector()
        if (keepLocalPinch) sendPinchToPhone()
    }

    private fun saveSettingsLocally() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putInt(KEY_HAPTIC_DURATION, hapticDurationMs.toInt())
            .putBoolean(KEY_VIBRATE_COUNTDOWN, vibrateOnCountdown)
            .putBoolean(KEY_BEEP_COUNTDOWN, beepOnCountdown)
            .putBoolean(KEY_PINCH_SHUTTER, pinchShutterEnabled)
            .putInt(KEY_PINCH_SENSITIVITY, pinchSensitivity)
            .putBoolean(KEY_PINCH_PAUSES_RECORDING, pinchPausesRecording)
            .apply()
    }

    private fun updatePinchButton() {
        if (!::binding.isInitialized) return
        showToggle(binding.btnPinch, pinchShutterEnabled, R.drawable.bg_btn_pinch_on)
        binding.btnPinch.contentDescription = if (pinchShutterEnabled) "Pinch on" else "Pinch off"
    }

    /** Flips double pinch here and tells the phone, so its next settings sync doesn't flip it back. */
    private fun togglePinch() {
        vibrate()
        pinchShutterEnabled = !pinchShutterEnabled
        Log.d(TAG, "Pinch toggled on watch: enabled=$pinchShutterEnabled")
        saveSettingsLocally()
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putLong(KEY_PINCH_TOGGLED_AT, System.currentTimeMillis())
            .apply()
        updatePinchDetector()
        binding.tvStatus.text = binding.btnPinch.contentDescription
        sendPinchToPhone()
    }

    private fun sendPinchToPhone() = sendToPhone(PATH_PINCH, if (pinchShutterEnabled) "on" else "off")

    private fun sendToPhone(path: String, message: String) {
        scope.launch {
            try {
                val mc = messageClient ?: return@launch
                for (node in Wearable.getNodeClient(this@RemoteActivity).connectedNodes.await()) {
                    mc.sendMessage(node.id, path, message.toByteArray()).await()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send $path $message", e)
            }
        }
    }

    /** Runs double pinch detection only while the remote is in front and the setting is on. */
    private fun updatePinchDetector() {
        pinchDetector?.stop()
        pinchDetector = null
        if (!isActive || !pinchShutterEnabled) return
        pinchDetector = DoublePinchDetector(this, PinchProfile.load(this), pinchSensitivity) { _, _ ->
            runOnUiThread {
                if (pinchPausesRecording && isRecording) {
                    Log.d(TAG, "Double pinch -> pause/resume")
                    tapWhileRecording("toggle_pause")
                } else {
                    Log.d(TAG, "Double pinch -> shutter")
                    triggerShutter()
                }
            }
        }.also { it.start() }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        pinchDetector?.suppress(PINCH_SUPPRESS_MS)
        return super.dispatchTouchEvent(ev)
    }

    private fun setupButtons() {
        fun bindButton(button: ImageButton, command: String, label: String) {
            button.setOnClickListener {
                Log.d(TAG, "Button clicked: $label ($command)")
                vibrate()
                sendCommand(command)
            }
            Log.d(TAG, "Button bound: $label -> ${button.id}")
        }

        // Preview: tap toggles it, and shutter photos get sent back to the watch while it's on
        binding.btnPreview.setOnClickListener {
            if (isVideoMode) {
                tapWhileRecording("video_snap")
                return@setOnClickListener
            }
            vibrate()
            previewMode = !previewMode
            Log.d(TAG, "Preview mode: $previewMode")
            binding.tvStatus.text = binding.btnPreview.contentDescription
        }
        updatePreviewButton()

        // Burst: tap toggles it, and the shutter fires a burst while it's on
        binding.btnBurstTimer.setOnClickListener {
            if (isVideoMode) {
                tapWhileRecording("toggle_pause")
                return@setOnClickListener
            }
            vibrate()
            burstMode = !burstMode
            Log.d(TAG, "Burst mode: $burstMode")
            binding.tvStatus.text = binding.btnBurstTimer.contentDescription
        }
        updateBurstButton()

        // Preview overlay buttons
        binding.btnPreviewSave.setOnClickListener {
            vibrate()
            binding.previewOverlay.visibility = View.GONE
            binding.tvStatus.text = "Saved"
        }
        binding.btnPreviewDelete.setOnClickListener {
            vibrate()
            lastPreviewUri?.let { uri ->
                sendCommand("delete_preview:$uri")
            }
            binding.previewOverlay.visibility = View.GONE
            binding.tvStatus.text = "Deleted"
        }

        binding.btnCapture.setOnClickListener {
            Log.d(TAG, "Shutter clicked")
            triggerShutter()
        }

        // Open camera / photo mode, long-press for gallery
        bindButton(binding.btnOpenCamera, "open_camera", "Camera")
        binding.btnOpenCamera.setOnLongClickListener {
            showButtonName("Gallery")
            sendCommand("open_gallery")
            true
        }

        // Flash toggle on/off, lit from what the phone reports back
        bindButton(binding.btnFlash, "toggle_flash", "Flash")
        updateFlashButton()

        // Flip / switch camera
        bindButton(binding.btnSwitch, "switch_camera", "Switch")

        // Video mode
        bindButton(binding.btnVideo, "open_video", "Video")

        binding.btnPinch.setOnClickListener { togglePinch() }
        updatePinchButton()

        // Help button
        binding.btnHelp.setOnClickListener {
            vibrate()
            startActivity(Intent(this, HelpActivity::class.java))
        }

        // Timer: tap cycles off -> 3 -> 5 -> 10, and the shutter counts down from it
        binding.btnTimer.setOnClickListener {
            vibrate()
            timerSeconds = TIMER_OPTIONS[(TIMER_OPTIONS.indexOf(timerSeconds) + 1) % TIMER_OPTIONS.size]
            Log.d(TAG, "Timer set to ${timerSeconds}s")
            binding.tvStatus.text = binding.btnTimer.contentDescription
        }
        updateTimerButton()

        // Hold: show the button's name and state, from the same label a screen reader uses
        listOf(
            binding.btnCapture, binding.btnHelp, binding.btnPinch, binding.btnVideo, binding.btnBurstTimer,
            binding.btnFlash, binding.btnSwitch, binding.btnTimer, binding.btnPreview,
        ).forEach { button ->
            button.setOnLongClickListener {
                showButtonName(button.contentDescription)
                true
            }
        }
    }

    /** Flashes a button's name in the status line, then puts the previous text back. */
    private fun showButtonName(name: CharSequence) {
        vibrate()
        buttonNameHandler.removeCallbacks(hideButtonName)
        if (binding.tvStatus.text.toString() != shownButtonName) statusBeforeButtonName = binding.tvStatus.text
        shownButtonName = name.toString()
        binding.tvStatus.text = name
        buttonNameHandler.postDelayed(hideButtonName, BUTTON_NAME_MS)
    }

    private fun startCountdown() {
        Log.d(TAG, "Timer: starting ${timerSeconds}s countdown")
        countdownTimer?.cancel()
        isCountdownActive = true
        binding.tvStatus.text = "$timerSeconds"
        countdownTimer = object : CountDownTimer(timerSeconds * COUNTDOWN_TICK_MS, COUNTDOWN_TICK_MS) {
            override fun onTick(millisUntilFinished: Long) {
                val secondsLeft = (millisUntilFinished / MS_PER_SECOND).toInt() + 1
                runOnUiThread {
                    binding.tvStatus.text = "$secondsLeft"
                }
                if (vibrateOnCountdown) vibrate()
                beep(BEEP_TICK_MS)
            }
            override fun onFinish() {
                isCountdownActive = false
                runOnUiThread {
                    binding.tvStatus.text = "Capturing..."
                }
                vibrate()
                beep(BEEP_FIRE_MS)
                fireShutter()
            }
        }.start()
    }

    private fun cancelCountdown() {
        countdownTimer?.cancel()
        countdownTimer = null
        isCountdownActive = false
        binding.tvStatus.text = "Cancelled"
    }

    override fun onResume() {
        super.onResume()
        Log.d(TAG, "onResume")
        isActive = true
        try {
            wakeLock?.acquire()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire wake lock", e)
        }
        // Reload here so changes made on the phone while paused (e.g. in Help) aren't missed
        loadSyncedSettings()
        try {
            messageClient?.addListener(this)
            Wearable.getDataClient(this).addListener(this)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add listeners", e)
        }
        checkConnection()
        // The phone only watches the camera while the remote is open
        sendToPhone(PATH_PRESENCE, "open")
        heartbeatHandler.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)
    }

    override fun onPause() {
        super.onPause()
        Log.d(TAG, "onPause")
        isActive = false
        updatePinchDetector()
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release wake lock", e)
        }
        heartbeatHandler.removeCallbacks(heartbeatRunnable)
        sendToPhone(PATH_PRESENCE, "closed")
        try {
            messageClient?.removeListener(this)
            Wearable.getDataClient(this).removeListener(this)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to remove listeners", e)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        heartbeatHandler.removeCallbacks(heartbeatRunnable)
        recordingTimerHandler.removeCallbacks(recordingTimerRunnable)
        buttonNameHandler.removeCallbacks(hideButtonName)
        countdownTimer?.cancel()
        toneGenerator?.release()
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release wake lock", e)
        }
        scopeJob.cancel()
    }


    private fun checkConnection() {
        scope.launch {
            try {
                val nodes = Wearable.getNodeClient(this@RemoteActivity).connectedNodes.await()
                Log.d(TAG, "Connected nodes: ${nodes.size}")
                runOnUiThread {
                    if (nodes.isNotEmpty()) {
                        binding.tvConnection.setBackgroundResource(R.drawable.bg_status_active)
                        binding.tvConnection.text = "Connected to ${nodes.first().displayName}"
                    } else {
                        binding.tvConnection.setBackgroundResource(R.drawable.bg_status_inactive)
                        binding.tvConnection.text = "No phone connected"
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to check connection", e)
                runOnUiThread {
                    binding.tvConnection.setBackgroundResource(R.drawable.bg_status_inactive)
                    binding.tvConnection.text = "Connection error"
                }
            }
        }
    }

    private fun sendCommand(command: String) {
        Log.d(TAG, "sendCommand: $command")
        binding.tvStatus.text = formatCommand(command)

        fun showSendFailure(message: String) = runOnUiThread {
            binding.tvStatus.text = message
            // A burst that never reached the phone mustn't leave the shutter in cancel mode
            if (command == "burst_capture") isBursting = false
        }

        scope.launch {
            try {
                val nodes = Wearable.getNodeClient(this@RemoteActivity).connectedNodes.await()
                Log.d(TAG, "Sending '$command' to ${nodes.size} node(s)")
                if (nodes.isEmpty()) {
                    Log.w(TAG, "No connected nodes for command: $command")
                    showSendFailure("No phone connected")
                    return@launch
                }
                val mc = messageClient ?: run {
                    Log.e(TAG, "MessageClient is null")
                    showSendFailure("API not available")
                    return@launch
                }
                for (node in nodes) {
                    mc.sendMessage(node.id, "/camera_remote", command.toByteArray()).await()
                    Log.d(TAG, "Command '$command' sent to ${node.displayName}")
                    runOnUiThread {
                        binding.tvStatus.text = "Sent: ${formatCommand(command)}"
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send command: $command", e)
                showSendFailure("Send failed")
            }
        }
    }

    private fun formatCommand(command: String): String {
        return when {
            command == "open_camera" -> "Opening..."
            command == "capture" || command == "preview_capture" -> "Capture"
            command == "burst_capture" -> "Burst"
            command == "toggle_flash" -> "Flash..."
            command == "switch_camera" -> "Switching..."
            command == "open_video" -> "Video..."
            command == "video_snap" -> "Snap..."
            command == "toggle_pause" -> if (isPaused) "Resuming..." else "Pausing..."
            command.startsWith("zoom_in") -> "Zoom +"
            command.startsWith("zoom_out") -> "Zoom \u2212"
            else -> command
        }
    }

    /**
     * The phone saw the camera's mode change on screen, often by hand on the phone.
     * Updates quietly, no buzz, and a recording picks up at its real elapsed time.
     */
    private fun followPhoneMode(mode: String) {
        val paused = mode.startsWith("paused")
        val recording = paused || mode.startsWith("recording")
        val elapsedSeconds = mode.substringAfter(':', "0").toLongOrNull() ?: 0L
        runOnUiThread {
            isVideoMode = mode != "photo"
            if (recording && !isRecording) {
                isRecording = true
                recordingStartTime = System.currentTimeMillis() - elapsedSeconds * MS_PER_SECOND
                recordingTimerHandler.removeCallbacks(recordingTimerRunnable)
                recordingTimerHandler.post(recordingTimerRunnable)
            } else if (!recording && isRecording) {
                isRecording = false
                recordingTimerHandler.removeCallbacks(recordingTimerRunnable)
                binding.tvStatus.text = formatStatus("recording_stopped")
            }
            if (recording) followPause(paused)
        }
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        if (messageEvent.path == PATH_STATUS) {
            val status = String(messageEvent.data)
            Log.d(TAG, "Status received from phone: $status")
            // Flash changed by hand on the phone: just recolor the button, quietly
            if (status.startsWith(PHONE_FLASH_PREFIX)) {
                runOnUiThread { flashOn = status == "${PHONE_FLASH_PREFIX}on" }
                return
            }
            if (status.startsWith(PHONE_MODE_PREFIX)) {
                followPhoneMode(status.removePrefix(PHONE_MODE_PREFIX))
                return
            }
            if (status == "captured") captureCount++
            when (status) {
                "video_camera_opened", "recording_started" -> isVideoMode = true
                "camera_opened", "photo_mode" -> isVideoMode = false
                "flash_on" -> flashOn = true
                "flash_off" -> flashOn = false
                "recording_paused" -> followPause(true)
                "recording_resumed" -> followPause(false)
            }

            // Handle recording state
            if (status == "recording_started") {
                // A burst or preview sent while the camera was in video turns into a recording
                isBursting = false
                isRecording = true
                recordingStartTime = System.currentTimeMillis()
                runOnUiThread {
                    binding.tvStatus.text = "\u25CF REC 00:00"
                    recordingTimerHandler.removeCallbacks(recordingTimerRunnable)
                    recordingTimerHandler.postDelayed(recordingTimerRunnable, RECORDING_TIMER_INTERVAL_MS)
                    vibrate()
                }
                return
            }
            if (status == "recording_stopped") {
                isBursting = false
                isRecording = false
                recordingTimerHandler.removeCallbacks(recordingTimerRunnable)
                runOnUiThread {
                    binding.tvStatus.text = "Recording saved"
                    vibrate()
                }
                return
            }

            // Flash, flip and the like leave the recording running, only leaving video ends it
            if (isRecording && status in RECORDING_ENDED_STATUSES) {
                isRecording = false
                recordingTimerHandler.removeCallbacks(recordingTimerRunnable)
            }

            runOnUiThread {
                val display = if (status == "captured" && captureCount > 1) {
                    "${formatStatus(status)} ($captureCount)"
                } else {
                    formatStatus(status)
                }
                binding.tvStatus.text = display
                val now = SystemClock.elapsedRealtime()
                val repeat = status == lastStatus && now - lastStatusAt < STATUS_REPEAT_QUIET_MS
                lastStatus = status
                lastStatusAt = now
                if (status !in QUIET_STATUSES && (!repeat || status in ALWAYS_BUZZ_STATUSES)) vibrate()
            }
        }
    }

    private fun formatStatus(status: String): String {
        // Phone couldn't run the burst; reset so the burst button doesn't stay in cancel mode
        if (status in BURST_FAILED_STATUSES) isBursting = false
        return when (status) {
            "camera_opened" -> "Camera ready"
            "captured" -> "Captured!"
            "capture_failed" -> "Capture failed"
            "camera_switched" -> "Switched"
            "switch_not_found" -> "Switch N/A"
            "flash_on" -> "Flash ON"
            "flash_off" -> "Flash OFF"
            "flash_not_found" -> "Flash N/A"
            "flash_low_battery" -> "Low battery"
            "recording_started" -> "\u25CF REC 00:00"
            "recording_stopped" -> "Recording saved"
            "video_camera_opened" -> "Video mode"
            "video_open_failed" -> "Video failed"
            "camera_open_failed" -> "Can't open camera"
            "camera_not_open" -> "Open camera first"
            "no_camera_app" -> "No camera app"
            "photo_mode" -> "Switching to photo..."
            "shutter_not_found" -> "Shutter N/A"
            "unknown_command" -> "Unknown command"
            "service_not_enabled" -> "Enable service!"
            "gallery_opened" -> "Gallery"
            "gallery_failed" -> "Gallery N/A"
            "camera_detected" -> "Camera ready"
            "preview_capturing" -> "Capturing\u2026"
            "preview_ready" -> "Preview"
            "preview_failed" -> "Preview N/A"
            "snap_taken" -> "Snap saved"
            "snap_not_found" -> "Snap N/A"
            "recording_paused" -> "Paused"
            "recording_resumed" -> "Resumed"
            "pause_not_found" -> "Pause N/A"
            "preview_deleted" -> "Deleted"
            "preview_delete_failed" -> "Delete failed"
            "preview_delete_denied" -> "Delete denied"
            "preview_delete_cancelled" -> "Delete cancelled"
            "burst_cancelled" -> {
                isBursting = false
                "Burst cancelled"
            }
            else -> {
                // Handle dynamic statuses like "burst_5", "timer_3s"
                when {
                    status.startsWith("burst_") && status.contains("_of_") -> {
                        // burst_2_of_5 -> "Burst 2/5"
                        val parts = status.removePrefix("burst_").split("_of_")
                        val current = parts[0].toIntOrNull() ?: 0
                        val total = parts[1].toIntOrNull() ?: 0
                        if (current >= total) isBursting = false
                        "Burst ${parts[0]}/${parts[1]}"
                    }
                    status.startsWith("burst_") -> {
                        isBursting = true
                        val count = status.removePrefix("burst_").toIntOrNull() ?: 0
                        "Burst $count\u00D7"
                    }
                    status.startsWith("timer_") -> {
                        val sec = status.removePrefix("timer_").removeSuffix("s")
                        "Timer $sec\u2026"
                    }
                    else -> status.replace("_", " ").replaceFirstChar { it.uppercase() }
                }
            }
        }
    }

    override fun onDataChanged(dataEvents: DataEventBuffer) {
        for (event in dataEvents) {
            if (event.type == DataEvent.TYPE_CHANGED) {
                when (event.dataItem.uri.path) {
                    PATH_SETTINGS -> {
                        applySyncedSettings(DataMapItem.fromDataItem(event.dataItem).dataMap, "Settings updated")
                    }
                    PATH_PREVIEW -> {
                        val dataMap = DataMapItem.fromDataItem(event.dataItem).dataMap
                        val imageBytes = dataMap.getByteArray("image")
                        val uri = dataMap.getString("uri")
                        if (imageBytes != null && imageBytes.isNotEmpty()) {
                            lastPreviewUri = uri
                            val bitmap = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size)
                            runOnUiThread {
                                binding.previewImage.setImageBitmap(bitmap)
                                binding.previewOverlay.visibility = View.VISIBLE
                                binding.tvStatus.text = "Preview"
                            }
                            Log.d(TAG, "Preview received: ${imageBytes.size} bytes, uri=$uri")
                        }
                    }
                }
            }
        }
    }

    /** The button ring has a fixed radius, so on a smaller watch it's shrunk evenly until it fits. */
    private fun fitToScreen() {
        val root = binding.root
        val screenRadius = min(root.width, root.height) / 2f - FIT_MARGIN_DP * resources.displayMetrics.density
        val reach = root.children.mapNotNull { child ->
            val params = child.layoutParams as? ConstraintLayout.LayoutParams ?: return@mapNotNull null
            if (params.circleConstraint == ConstraintLayout.LayoutParams.UNSET) return@mapNotNull null
            params.circleRadius + max(child.width, child.height) / 2f
        }.maxOrNull() ?: return
        val scale = min(1f, screenRadius / reach)
        Log.d(TAG, "Fit to screen: ${root.width}x${root.height}px, ring reaches ${reach.toInt()}px, scale=$scale")
        root.scaleX = scale
        root.scaleY = scale
    }

    private fun applyDynamicBackground() {
        try {
            val typedArray = obtainStyledAttributes(intArrayOf(
                com.google.android.material.R.attr.colorSurface
            ))
            val surfaceColor = typedArray.getColor(0, Color.BLACK)
            typedArray.recycle()
            binding.root.setBackgroundColor(surfaceColor)
            // Shows around the remote when it's shrunk to fit
            window.decorView.setBackgroundColor(surfaceColor)
            Log.d(TAG, "Applied Material You dynamic background")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to apply dynamic background, using black", e)
            binding.root.setBackgroundColor(Color.BLACK)
        }
    }

    private val processZoomRunnable = object : Runnable {
        override fun run() {
            if (zoomQueue.isNotEmpty()) {
                // Batch all consecutive same-direction ticks into one command
                val direction = zoomQueue.removeAt(0)
                var steps = 1
                while (zoomQueue.isNotEmpty() && zoomQueue[0] == direction) {
                    zoomQueue.removeAt(0)
                    steps++
                }
                // Scale steps with power curve: slow=precise (1→1), fast=accelerated (5→11, 10→32)
                val scaledSteps = Math.ceil(Math.pow(steps.toDouble(), 1.5)).toInt()
                val dir = if (direction.startsWith("zoom_in")) "zoom_in" else "zoom_out"
                sendCommand("$dir:$scaledSteps")
                lastZoomSentTime = System.currentTimeMillis()
                // Always schedule next check — more ticks may arrive during the wait
                heartbeatHandler.postDelayed(this, ZOOM_INTERVAL_MS)
            } else {
                isProcessingZoom = false
            }
        }
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_SCROLL &&
            event.isFromSource(InputDeviceCompat.SOURCE_ROTARY_ENCODER)) {
            pinchDetector?.suppress(PINCH_SUPPRESS_MS, "bezel")
            val delta = -event.getAxisValue(MotionEventCompat.AXIS_SCROLL)

            // Queue rotation ticks — they arrive ~10ms apart from bezel
            if (delta > 0) {
                zoomQueue.add("zoom_in:1")
            } else if (delta < 0) {
                zoomQueue.add("zoom_out:1")
            }

            if (!isProcessingZoom) {
                isProcessingZoom = true
                // Ensure minimum interval since last command sent
                val elapsed = System.currentTimeMillis() - lastZoomSentTime
                val delay = maxOf(0L, ZOOM_INTERVAL_MS - elapsed)
                heartbeatHandler.postDelayed(processZoomRunnable, delay)
            }
            vibrate()
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    /** Logged beeps never shook the sensor, so unlike a buzz they don't pause pinch detection. */
    private fun beep(ms: Int) {
        if (!beepOnCountdown) return
        toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP, ms)
    }

    private fun vibrate() {
        pinchDetector?.blank(hapticDurationMs + FEEDBACK_TAIL_MS, "buzz")
        try {
            vibrator?.vibrate(VibrationEffect.createOneShot(hapticDurationMs, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (e: Exception) {
            Log.w(TAG, "Vibration failed", e)
        }
    }
}
