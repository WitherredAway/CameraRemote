package com.cameraremote.wear

import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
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
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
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

class RemoteActivity : AppCompatActivity(), MessageClient.OnMessageReceivedListener, DataClient.OnDataChangedListener {

    companion object {
        private const val TAG = "RemoteActivity"

        // Defaults
        private const val DEFAULT_HAPTIC_DURATION_MS = 15
        private const val DEFAULT_TIMER_SECONDS = 3

        // Timing
        private const val RECORDING_TIMER_INTERVAL_MS = 500L
        private const val HEARTBEAT_INTERVAL_MS = 30_000L
        private const val COUNTDOWN_TICK_MS = 1000L
        private const val MS_PER_SECOND = 1000L
        private const val SECONDS_PER_MINUTE = 60

        // Timer duration cycle (long-press to cycle)
        private val TIMER_DURATION_OPTIONS = intArrayOf(3, 5, 10)

        // SharedPreferences
        private const val PREFS_NAME = "watch_settings"
        private const val KEY_HAPTIC_DURATION = "haptic_duration_ms"
        private const val KEY_TIMER_SECONDS = "default_timer_seconds"
        private const val KEY_VIBRATE_COUNTDOWN = "vibrate_on_countdown"
        private const val KEY_PINCH_SHUTTER = "pinch_shutter_enabled"
        private const val KEY_PINCH_SENSITIVITY = "pinch_sensitivity"
        private const val KEY_PINCH_USES_TIMER = "pinch_uses_timer"

        // Our own buzzes and screen taps jolt the watch too, so pinch detection skips them
        private const val PINCH_SUPPRESS_MS = 300L

        // Message/Data paths
        private const val PATH_COMMAND = "/camera_remote"
        private const val CANCEL_BADGE = "\u00D7"
        private const val PATH_STATUS = "/camera_remote/status"
        private const val PATH_SETTINGS = "/camera_remote/settings"
        private const val PATH_PINCH = "/camera_remote/pinch"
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
            "camera_not_open", "shutter_not_found", "capture_failed", "service_not_enabled"
        )
    }

    private lateinit var binding: ActivityRemoteBinding
    private val scopeJob = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.IO + scopeJob)
    private var vibrator: Vibrator? = null
    private var messageClient: MessageClient? = null
    private var timerSeconds = DEFAULT_TIMER_SECONDS
        set(value) {
            field = value
            updateTimerButton()
        }
    private var countdownTimer: CountDownTimer? = null
    private var isCountdownActive = false
        set(value) { field = value; updateTimerButton() }
    private var hapticDurationMs = DEFAULT_HAPTIC_DURATION_MS.toLong()
    private var vibrateOnCountdown = true
    private var pinchShutterEnabled = false
        set(value) { field = value; updatePinchButton() }
    private var pinchSensitivity = 0
    private var pinchUsesTimer = true
    private var pinchDetector: DoublePinchDetector? = null
    private var isActive = false
    private var captureCount = 0
    private var lastPreviewUri: String? = null
    private var lastStatus: String? = null
    private var lastStatusAt = 0L
    private var isRecording = false
        set(value) { field = value; updateShutterIcon() }
    private var isVideoMode = false
        set(value) { field = value; updateShutterIcon() }
    private var isBursting = false
        set(value) { field = value; updateBurstButton() }
    private var isBurstCountdown = false
        set(value) { field = value; updateBurstButton(); updateTimerButton() }
    private var wakeLock: PowerManager.WakeLock? = null
    private var recordingStartTime = 0L
    private val recordingTimerHandler = Handler(Looper.getMainLooper())
    private val recordingTimerRunnable = object : Runnable {
        override fun run() {
            if (isRecording) {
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
    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            checkConnection()
            heartbeatHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(savedInstanceState)
        Log.d(TAG, "onCreate started")
        binding = ActivityRemoteBinding.inflate(layoutInflater)
        setContentView(binding.root)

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

    /** Shutter shows a red dot in video mode and a red square while recording. */
    private fun updateShutterIcon() = runOnUiThread {
        binding.btnCapture.setImageResource(
            when {
                isRecording -> R.drawable.ic_shutter_stop
                isVideoMode -> R.drawable.ic_shutter_record
                else -> 0
            }
        )
    }

    private fun cancelBurst() {
        isBursting = false
        sendCommand("cancel_burst")
    }

    private fun updateBurstButton() = showCancellable(
        binding.btnBurstTimer, binding.burstBadge, isBursting || isBurstCountdown,
        R.drawable.bg_btn_burst, null, "Burst Timer", "Cancel burst"
    )

    private fun updateTimerButton() {
        if (!::binding.isInitialized) return
        showCancellable(
            binding.btnTimer, binding.timerBadge, isCountdownActive && !isBurstCountdown,
            R.drawable.bg_btn_timer, timerSeconds.toString(), "Timer", "Cancel timer"
        )
    }

    /** A button turns red with a cross badge while what it started can be cancelled. */
    private fun showCancellable(button: ImageButton, badge: TextView, active: Boolean, idleBackground: Int,
                                idleBadge: String?, idleLabel: String, cancelLabel: String) {
        button.setBackgroundResource(if (active) R.drawable.bg_btn_cancel else idleBackground)
        badge.text = if (active) CANCEL_BADGE else idleBadge.orEmpty()
        badge.visibility = if (active || idleBadge != null) View.VISIBLE else View.GONE
        button.contentDescription = if (active) cancelLabel else idleLabel
    }

    private fun triggerShutter() {
        vibrate()
        if (isBursting) {
            cancelBurst()
        } else {
            sendCommand("capture")
        }
    }

    private fun loadSyncedSettings() {
        // Load from local cache first
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        hapticDurationMs = prefs.getInt(KEY_HAPTIC_DURATION, DEFAULT_HAPTIC_DURATION_MS).toLong()
        timerSeconds = prefs.getInt(KEY_TIMER_SECONDS, DEFAULT_TIMER_SECONDS)
        vibrateOnCountdown = prefs.getBoolean(KEY_VIBRATE_COUNTDOWN, true)
        pinchShutterEnabled = prefs.getBoolean(KEY_PINCH_SHUTTER, false)
        pinchSensitivity = prefs.getInt(KEY_PINCH_SENSITIVITY, 0)
        pinchUsesTimer = prefs.getBoolean(KEY_PINCH_USES_TIMER, true)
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
        timerSeconds = dataMap.getInt(KEY_TIMER_SECONDS, DEFAULT_TIMER_SECONDS)
        vibrateOnCountdown = dataMap.getBoolean(KEY_VIBRATE_COUNTDOWN, true)
        val pinchChanged = pinchShutterEnabled != dataMap.getBoolean(KEY_PINCH_SHUTTER, false) ||
            pinchSensitivity != dataMap.getInt(KEY_PINCH_SENSITIVITY, 0)
        pinchShutterEnabled = dataMap.getBoolean(KEY_PINCH_SHUTTER, false)
        pinchSensitivity = dataMap.getInt(KEY_PINCH_SENSITIVITY, 0)
        pinchUsesTimer = dataMap.getBoolean(KEY_PINCH_USES_TIMER, true)
        saveSettingsLocally()
        Log.d(TAG, "$source: haptic=${hapticDurationMs}ms, timer=${timerSeconds}s, vibrateCountdown=$vibrateOnCountdown, " +
            "pinch=$pinchShutterEnabled, pinchSensitivity=$pinchSensitivity, pinchUsesTimer=$pinchUsesTimer")
        if (pinchChanged) updatePinchDetector()
    }

    private fun saveSettingsLocally() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putInt(KEY_HAPTIC_DURATION, hapticDurationMs.toInt())
            .putInt(KEY_TIMER_SECONDS, timerSeconds)
            .putBoolean(KEY_VIBRATE_COUNTDOWN, vibrateOnCountdown)
            .putBoolean(KEY_PINCH_SHUTTER, pinchShutterEnabled)
            .putInt(KEY_PINCH_SENSITIVITY, pinchSensitivity)
            .putBoolean(KEY_PINCH_USES_TIMER, pinchUsesTimer)
            .apply()
    }

    private fun updatePinchButton() {
        if (!::binding.isInitialized) return
        binding.btnPinch.setBackgroundResource(if (pinchShutterEnabled) R.drawable.bg_btn_pinch_on else R.drawable.bg_btn_pinch_off)
        binding.btnPinch.contentDescription = if (pinchShutterEnabled) "Double pinch on" else "Double pinch off"
    }

    /** Flips double pinch here and tells the phone, so its next settings sync doesn't flip it back. */
    private fun togglePinch() {
        vibrate()
        pinchShutterEnabled = !pinchShutterEnabled
        Log.d(TAG, "Pinch toggled on watch: enabled=$pinchShutterEnabled")
        saveSettingsLocally()
        updatePinchDetector()
        binding.tvStatus.text = if (pinchShutterEnabled) "Pinch on" else "Pinch off"
        val data = (if (pinchShutterEnabled) "on" else "off").toByteArray()
        scope.launch {
            try {
                val mc = messageClient ?: return@launch
                for (node in Wearable.getNodeClient(this@RemoteActivity).connectedNodes.await()) {
                    mc.sendMessage(node.id, PATH_PINCH, data).await()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send pinch toggle", e)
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
                if (pinchUsesTimer) {
                    Log.d(TAG, "Double pinch -> timer")
                    toggleCountdown()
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

        // Preview button
        binding.btnPreview.setOnClickListener {
            vibrate()
            sendCommand("preview_capture")
        }

        // Burst Timer button: countdown then burst capture
        binding.btnBurstTimer.setOnClickListener {
            vibrate()
            if (isBurstCountdown) {
                Log.d(TAG, "Burst clicked: cancelling countdown")
                cancelCountdown()
                return@setOnClickListener
            }
            if (isBursting) {
                Log.d(TAG, "Burst clicked: cancelling burst")
                cancelBurst()
                return@setOnClickListener
            }
            countdownTimer?.cancel()
            isCountdownActive = true
            isBurstCountdown = true
            val totalMs = timerSeconds * COUNTDOWN_TICK_MS
            countdownTimer = object : CountDownTimer(totalMs, COUNTDOWN_TICK_MS) {
                override fun onTick(millisUntilFinished: Long) {
                    val secondsLeft = (millisUntilFinished / MS_PER_SECOND) + 1
                    runOnUiThread { binding.tvStatus.text = "Burst $secondsLeft\u2026" }
                    if (vibrateOnCountdown) vibrate()
                }
                override fun onFinish() {
                    isCountdownActive = false
                    isBurstCountdown = false
                    isBursting = true
                    sendCommand("burst_capture")
                    runOnUiThread { binding.tvStatus.text = "Burst!" }
                    vibrate()
                }
            }.start()
        }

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

        // Shutter: tap to capture (or cancel burst if bursting), long-press for burst mode
        binding.btnCapture.setOnClickListener {
            vibrate()
            if (isBursting) {
                Log.d(TAG, "Shutter clicked: cancelling burst")
                cancelBurst()
            } else {
                Log.d(TAG, "Shutter clicked: capture")
                sendCommand("capture")
            }
        }
        binding.btnCapture.setOnLongClickListener {
            vibrate()
            isBursting = true
            sendCommand("burst_capture")
            true
        }

        // Open camera / photo mode, long-press for gallery
        bindButton(binding.btnOpenCamera, "open_camera", "Camera")
        binding.btnOpenCamera.setOnLongClickListener {
            vibrate()
            sendCommand("open_gallery")
            true
        }

        // Flash toggle on/off
        bindButton(binding.btnFlash, "toggle_flash", "Flash")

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

        // Timer: tap to start/cancel countdown, long-press to change duration
        binding.btnTimer.setOnClickListener { toggleCountdown() }
        binding.btnTimer.setOnLongClickListener {
            timerSeconds = when (timerSeconds) {
                3 -> 5
                5 -> 10
                else -> 3
            }
            vibrate()
            binding.tvStatus.text = "Timer: ${timerSeconds}s"
            true
        }
    }

    /** The timer button: starts a countdown, or cancels the running one. */
    private fun toggleCountdown() {
        vibrate()
        if (isCountdownActive) {
            Log.d(TAG, "Timer: cancelling countdown")
            cancelCountdown()
        } else {
            Log.d(TAG, "Timer: starting ${timerSeconds}s countdown")
            startCountdown()
        }
    }

    private fun startCountdown() {
        countdownTimer?.cancel()
        isBurstCountdown = false
        isCountdownActive = true
        binding.tvStatus.text = "$timerSeconds"
        countdownTimer = object : CountDownTimer(timerSeconds * COUNTDOWN_TICK_MS, COUNTDOWN_TICK_MS) {
            override fun onTick(millisUntilFinished: Long) {
                val secondsLeft = (millisUntilFinished / MS_PER_SECOND).toInt() + 1
                runOnUiThread {
                    binding.tvStatus.text = "$secondsLeft"
                }
                if (vibrateOnCountdown) vibrate()
            }
            override fun onFinish() {
                isCountdownActive = false
                runOnUiThread {
                    binding.tvStatus.text = "Capturing..."
                }
                vibrate()
                sendCommand("capture")
            }
        }.start()
    }

    private fun cancelCountdown() {
        countdownTimer?.cancel()
        countdownTimer = null
        isCountdownActive = false
        isBurstCountdown = false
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
        countdownTimer?.cancel()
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
            command == "capture" -> "Capture"
            command == "toggle_flash" -> "Flash..."
            command == "switch_camera" -> "Switching..."
            command == "open_video" -> "Video..."
            command.startsWith("zoom_in") -> "Zoom +"
            command.startsWith("zoom_out") -> "Zoom \u2212"
            else -> command
        }
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        if (messageEvent.path == PATH_STATUS) {
            val status = String(messageEvent.data)
            Log.d(TAG, "Status received from phone: $status")
            if (status == "captured") captureCount++
            when (status) {
                "video_camera_opened", "recording_started" -> isVideoMode = true
                "camera_opened", "photo_mode" -> isVideoMode = false
            }

            // Handle recording state
            if (status == "recording_started") {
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
                isRecording = false
                recordingTimerHandler.removeCallbacks(recordingTimerRunnable)
                runOnUiThread {
                    binding.tvStatus.text = "Recording saved"
                    vibrate()
                }
                return
            }

            // Stop recording timer if any other status comes in
            if (isRecording && status != "recording_started") {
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

    private fun applyDynamicBackground() {
        try {
            val typedArray = obtainStyledAttributes(intArrayOf(
                com.google.android.material.R.attr.colorSurface
            ))
            val surfaceColor = typedArray.getColor(0, Color.BLACK)
            typedArray.recycle()
            binding.root.setBackgroundColor(surfaceColor)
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
            pinchDetector?.suppress(PINCH_SUPPRESS_MS)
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

    private fun vibrate() {
        pinchDetector?.suppress(hapticDurationMs + PINCH_SUPPRESS_MS)
        try {
            vibrator?.vibrate(VibrationEffect.createOneShot(hapticDurationMs, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (e: Exception) {
            Log.w(TAG, "Vibration failed", e)
        }
    }
}
