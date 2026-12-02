package com.cameraremote.mobile

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.os.Build
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import java.io.ByteArrayOutputStream

class CameraControlService : AccessibilityService() {

    companion object {
        const val TAG = "CameraControlService"
        private const val NOTIFICATION_CHANNEL_ID = "camera_remote_service"
        private const val NOTIFICATION_ID = 1001
        var instance: CameraControlService? = null
            private set
        val isRunning: Boolean get() = instance != null

        // The watch repeats "open" every 30s, so a remote that died without saying "closed" times out
        private const val REMOTE_TIMEOUT_MS = 90_000L
        @Volatile private var remoteOpenAt = 0L
        val isRemoteOpen: Boolean get() = System.currentTimeMillis() - remoteOpenAt < REMOTE_TIMEOUT_MS

        private const val UI_DUMP_AFTER_COMMAND_DELAY_MS = 1200L
        // Camera screens change constantly, so mode checks are batched to at most 2 a second
        private const val SCREEN_CHECK_DELAY_MS = 500L
        private const val SECONDS_PER_MINUTE = 60
        private const val MAX_UI_DUMPS = 10
        private val uiDumps = ArrayDeque<String>()

        private val CAMERA_INTENT_ACTIONS = listOf(
            MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA,
            MediaStore.INTENT_ACTION_VIDEO_CAMERA,
            MediaStore.ACTION_IMAGE_CAPTURE
        )

        /** Packages of installed apps that register as a camera. */
        fun installedCameraPackages(context: Context): Set<String> =
            CAMERA_INTENT_ACTIONS
                .flatMap { context.packageManager.queryIntentActivities(Intent(it), 0) }
                .map { it.activityInfo.packageName }
                .toSet()
        private const val MAX_COMMAND_HISTORY = 60
        private val commandHistory = ArrayDeque<String>()

        private fun recordHistory(entry: String) {
            val time = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
            synchronized(commandHistory) {
                commandHistory.addLast("[$time] $entry")
                while (commandHistory.size > MAX_COMMAND_HISTORY) commandHistory.removeFirst()
            }
        }

        /** Recent watch commands, what was tapped for them, and the status sent back. */
        fun getCommandHistory(): String = synchronized(commandHistory) {
            if (commandHistory.isEmpty()) "(No watch commands received yet)"
            else commandHistory.joinToString("\n")
        }

        /** Recent camera screen dumps (every button/label the service could see), oldest first. */
        fun getRecentUiDumps(): String = synchronized(uiDumps) {
            if (uiDumps.isEmpty()) "(No UI dumps captured yet — open the camera and press some watch buttons first)"
            else uiDumps.joinToString("\n")
        }

        // Message/Data paths
        private const val PATH_PREVIEW = "/camera_remote/preview"
        private const val PATH_STATUS = "/camera_remote/status"

        // Timing constants
        private const val MODE_SWITCH_DELAY_MS = 800L
        private const val FLASH_SUBMENU_RETRY_DELAY_MS = 500L
        private const val PREVIEW_POLL_MS = 500L
        private const val PREVIEW_TIMEOUT_MS = 8000L
        private const val MS_PER_SECOND = 1000L
        private const val TILE_TIMER_SECONDS = 3L
        private const val BURST_CAPTURE_INTERVAL_MS = 500L
        private const val BURST_CAPTURE_FLASH_INTERVAL_MS = 900L
        private const val BURST_SHUTTER_RETRY_DELAY_MS = 100L
        private const val BURST_SHUTTER_MAX_RETRIES = 20
        private const val ZOOM_GESTURE_DURATION_MS = 150L

        // Zoom
        private const val ZOOM_BASE_OFFSET_FRACTION = 0.1f
        private const val ZOOM_MAX_STEPS = 5
        // Fingers starting near the screen edge trigger the system back gesture
        private const val ZOOM_MAX_OFFSET_FRACTION = 0.35f

        // Flash submenu detection
        private const val FLASH_SUBMENU_SCREEN_TOP_FRACTION = 3f / 10f
        private const val FLASH_SUBMENU_MIN_NODE_SIZE = 10
        private const val FLASH_SUBMENU_TOOLBAR_THRESHOLD = 150
        private const val FLASH_SUBMENU_MAX_RETRIES = 1
        private const val FLASH_TOAST_WINDOW_MS = 3000L

        // Preview image
        private const val PREVIEW_IN_SAMPLE_SIZE = 4
        private const val PREVIEW_MAX_DIMENSION = 300f
        private const val PREVIEW_JPEG_QUALITY = 70
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var messageClient: MessageClient
    private lateinit var settings: SettingsManager
    private var burstCancelled = false
    private var burstNextShot: Runnable? = null

    // Common content descriptions for camera controls across popular camera apps
    private val shutterDescriptions = listOf(
        "shutter", "take photo", "capture", "camera button", "take picture",
        "shoot", "snap", "photograph", "shutter button",
        "capture button", "camera shutter"
    )
    private val recordDescriptions = listOf(
        "record", "start recording", "record video", "stop recording",
        "recording", "record button"
    )
    private val stopRecordingDescriptions = listOf("stop recording", "stop video")
    private val startRecordingDescriptions = listOf("start recording", "record video")
    private val recordingTimeLabels = listOf("recording time")
    private val pauseLabels = listOf("pause", "pause recording")
    private val resumeLabels = listOf("resume", "resume recording", "continue recording")
    // Samsung's still button while recording is "Capture"
    private val snapshotLabels = listOf("capture", "snapshot", "take snapshot", "take photo", "take a photo while recording")
    private val switchCameraDescriptions = listOf(
        "switch camera", "flip camera", "toggle camera", "front camera",
        "rear camera", "rotate camera", "selfie",
        "change camera", "switch to front", "switch to rear",
        "camera switch", "swap camera", "camera flip",
        "facing", "switch lens", "lens switch",
        "reverse camera", "camera facing", "switch"
    )
    // Menu items that count as "on", best first. Aura lights are vivo's
    private val flashOnOptions = listOf("flash on", "aura light always on", "aura screen light", "on")
    private val flashDescriptions = listOf(
        "flash mode", "toggle flash", "flash button",
        "flash off", "flash on", "flash auto"
    )
    private val videoDescriptions = listOf(
        "video", "record", "video mode", "switch to video",
        "start recording", "record video", "movie", "camcorder"
    )
    // "x mode" first, so a mode tab wins over an unrelated button that's just "Photo"
    private val videoModeLabels = listOf("video mode", "video", "movie")
    private val photoModeLabels = listOf("photo mode", "photo")
    private val photoModeDescriptions = listOf(
        "photo", "photo mode", "switch to photo", "camera mode"
    )

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        messageClient = Wearable.getMessageClient(this)
        settings = SettingsManager(this)
        createNotificationChannel()
        cancelServiceNotification()
        Log.d(TAG, "CameraControlService connected and ready")
    }

    private var lastCameraDetected = false
    private var cameraPackage: String? = null
    private var lastScreen: CameraScreen? = null
    private var pendingScreen: CameraScreen? = null
    private var screenCheckPending = false
    private var lastFlashText: String? = null
    private val screenCheck = Runnable { reportScreenChange() }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!isRemoteOpen) return
        if (event?.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            onToast(event)
            return
        }
        // Detect when camera app opens/closes and notify watch
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) checkForegroundApp()
        if (lastCameraDetected && event?.packageName?.toString() == cameraPackage) scheduleScreenCheck()
    }

    private fun checkForegroundApp() {
        val root = rootInActiveWindow ?: return
        val isCameraApp = isCameraAppInForeground(root)
        val pkg = root.packageName?.toString()
        root.recycle()
        if (isCameraApp && !lastCameraDetected) {
            lastCameraDetected = true
            cameraPackage = pkg
            sendStatusToWatch("camera_detected")
            handler.postDelayed({ captureUiDump("camera detected") }, UI_DUMP_AFTER_COMMAND_DELAY_MS)
        } else if (!isCameraApp && lastCameraDetected) {
            forgetCamera()
        }
    }

    private fun forgetCamera() {
        lastCameraDetected = false
        cameraPackage = null
        lastScreen = null
        pendingScreen = null
    }

    private fun scheduleScreenCheck() {
        if (screenCheckPending) return
        screenCheckPending = true
        handler.postDelayed(screenCheck, SCREEN_CHECK_DELAY_MS)
    }

    /** Camera events are ignored until the watch remote opens, then the current screen is read fresh. */
    fun onRemotePresence(open: Boolean) {
        val wasOpen = isRemoteOpen
        remoteOpenAt = if (open) System.currentTimeMillis() else 0L
        Log.d(TAG, "Watch remote ${if (open) "open" else "closed"}")
        if (open == wasOpen) return
        recordHistory("remote ${if (open) "open" else "closed"}")
        forgetCamera()
        if (open) {
            checkForegroundApp()
            if (lastCameraDetected) scheduleScreenCheck()
        }
    }

    /** Toasts carry no Notification. Samsung refuses flash on low battery with one instead of the menu. */
    private fun onToast(event: AccessibilityEvent) {
        if (event.parcelableData is android.app.Notification || event.packageName?.toString() != cameraPackage) return
        val text = event.text.joinToString(" ")
        recordHistory("  toast: $text")
        if (System.currentTimeMillis() - flashAttemptAt < FLASH_TOAST_WINDOW_MS && text.contains("battery", ignoreCase = true)) {
            flashAttemptAt = 0
            flashBlocked = true
            sendStatusToWatch("flash_low_battery")
        }
    }

    /** Tells the watch when the camera's mode changes, including changes made on the phone. */
    private fun reportScreenChange() {
        screenCheckPending = false
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != cameraPackage) {
            root.recycle()
            return
        }
        reportFlashChange(root)
        val screen = readCameraScreen(root)
        if (screen == lastScreen) pendingScreen = null
        if (screen == null || screen == lastScreen) {
            root.recycle()
            return
        }
        // Mode animations show in-between frames (e.g. "Take picture" under "Video, Mode"),
        // so a new mode only counts once it reads the same twice in a row
        if (screen != pendingScreen) {
            pendingScreen = screen
            root.recycle()
            scheduleScreenCheck()
            return
        }
        pendingScreen = null
        val elapsed = if (screen.isRecording) recordingElapsedSeconds(root) else 0
        root.recycle()
        lastScreen = screen
        Log.d(TAG, "Camera screen is now $screen")
        // Hand-made changes like a pause otherwise never show up in exported logs
        captureUiDump("screen is now $screen")
        isRecording = screen.isRecording
        sendStatusToWatch(
            when (screen) {
                CameraScreen.PHOTO -> "mode_photo"
                CameraScreen.VIDEO -> "mode_video"
                CameraScreen.RECORDING -> "mode_recording:$elapsed"
                CameraScreen.PAUSED -> "mode_paused:$elapsed"
            }
        )
    }

    /**
     * The flash button's label holds its state ([readFlashButtonText]), so a
     * change made on the phone reaches the watch. Auto and unknown texts are left alone.
     */
    private fun reportFlashChange(root: AccessibilityNodeInfo) {
        val text = readFlashButtonText(root)
        if (text == null || text == lastFlashText) return
        lastFlashText = text
        val on = flashStateOf(text)
        Log.d(TAG, "Flash button text is now '$text' (on=$on)")
        if (on == null || on == flashOn) return
        flashOn = on
        sendStatusToWatch(if (on) "phone_flash_on" else "phone_flash_off")
    }

    /** Samsung: desc "Flash", text "BACK_TORCH_OFF". vivo: desc "Flash,Off" or "Flash,Flash on". */
    private fun readFlashButtonText(root: AccessibilityNodeInfo): String? {
        val nodes = root.findAccessibilityNodeInfosByText("flash")
        val text = nodes.firstNotNullOfOrNull { node ->
            val desc = node.contentDescription?.toString()?.trim() ?: return@firstNotNullOfOrNull null
            when {
                desc.equals("flash", ignoreCase = true) -> node.text?.toString()
                desc.startsWith("flash,", ignoreCase = true) -> desc.substringAfter(',').trim()
                else -> null
            }
        }?.uppercase()
        for (node in nodes) node.recycle()
        return text
    }

    private fun flashStateOf(text: String?): Boolean? = when {
        text == null -> null
        text == "OFF" || text.endsWith("_OFF") || text.endsWith(" OFF") -> false
        "AUTO" in text -> null
        text == "ON" || text.endsWith("_ON") || text.endsWith(" ON") -> true
        // vivo's "Aura screen light"
        "LIGHT" in text -> true
        else -> null
    }

    /** Reads an on-screen recording clock like 00:01:07 or 01:07, 0 when there isn't one. */
    private fun recordingElapsedSeconds(root: AccessibilityNodeInfo): Int {
        val clock = Regex("""^\d{1,2}(:\d{2}){1,2}$""")
        val nodes = findAllNodes(root)
        val seconds = nodes.firstNotNullOfOrNull { node ->
            node.text?.toString()?.trim()?.takeIf { clock.matches(it) }
                ?.split(':')?.fold(0) { total, part -> total * SECONDS_PER_MINUTE + part.toInt() }
        }
        recycleNodes(nodes)
        return seconds ?: 0
    }

    override fun onInterrupt() {
        Log.d(TAG, "CameraControlService interrupted")
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        showServiceStoppedNotification()
        Log.d(TAG, "CameraControlService destroyed")
    }

    // Track flash state for direct toggling
    private var flashOn = false
    // A new dispatchGesture cancels the running one, so ticks arriving mid-pinch are summed
    // here (positive = in) and sent as one pinch when it ends
    private var zoomInFlight = false
    private var pendingZoomSteps = 0
    // Track video recording state
    private var isRecording = false

    private fun requireCameraOpen(action: () -> Unit) {
        val root = rootInActiveWindow
        if (root != null && isCameraAppInForeground(root)) {
            root.recycle()
            action()
        } else {
            root?.recycle()
            sendStatusToWatch("camera_not_open")
        }
    }

    fun handleCommand(command: String) {
        Log.d(TAG, "handleCommand: $command")
        recordHistory("command $command")
        // A command means the remote is open, even if its "open" got lost
        onRemotePresence(true)

        // Parse zoom commands with steps: "zoom_in:3" or "zoom_out:2"
        // Handle delete_preview with URI parameter
        if (command.startsWith("delete_preview:")) {
            val uriStr = command.removePrefix("delete_preview:")
            deletePreview(uriStr)
            return
        }

        if (command.startsWith("zoom_in:") || command.startsWith("zoom_out:")) {
            val parts = command.split(":")
            val zoomIn = command.startsWith("zoom_in")
            val steps = parts.getOrNull(1)?.toIntOrNull() ?: 1
            requireCameraOpen { zoom(zoomIn = zoomIn, steps = steps) }
            return
        }

        captureUiDump("before $command")
        handler.postDelayed({ captureUiDump("after $command") }, UI_DUMP_AFTER_COMMAND_DELAY_MS)

        when (command) {
            "open_camera" -> openCamera()
            "capture" -> capture()
            "video_snap" -> requireCameraOpen { videoSnap() }
            "toggle_pause" -> requireCameraOpen { togglePause() }
            "open_video" -> openVideoCamera()
            "switch_camera" -> requireCameraOpen { switchCamera() }
            "toggle_flash" -> requireCameraOpen { toggleFlash() }
            "zoom_in" -> requireCameraOpen { zoom(zoomIn = true, steps = 1) }
            "zoom_out" -> requireCameraOpen { zoom(zoomIn = false, steps = 1) }
            "open_gallery" -> openGallery()
            "burst_capture" -> {
                burstCancelled = false
                withCameraOpen { inPhotoModeOrShutter { burstCapture() } }
            }
            "cancel_burst" -> cancelBurst()
            "capture_timer" -> captureWithTimer()
            "preview_capture" -> withCameraOpen { inPhotoModeOrShutter { previewCapture() } }
            else -> {
                Log.w(TAG, "Unknown command: $command")
                sendStatusToWatch("unknown_command")
            }
        }
    }

    /** Like startActivity, but wakes the screen first when it's off. */
    private fun startCamera(intent: Intent) {
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (power.isInteractive) {
            startActivity(intent)
            return
        }
        // Resolved here so a missing camera still throws to the caller's fallback
        if (intent.resolveActivity(packageManager) == null) throw ActivityNotFoundException(intent.action)
        Log.d(TAG, "startCamera: screen is off, waking it first")
        startActivity(WakeScreenActivity.wrap(this, intent))
    }

    private fun openCamera() {
        // Leaving video ends a recording, same as the watch assumes
        isRecording = false
        if (switchModeInApp(toVideo = false)) return
        try {
            val intent = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            Log.d(TAG, "openCamera: launching STILL_IMAGE_CAMERA intent")
            startCamera(intent)
            sendStatusToWatch("camera_opened")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open camera with STILL_IMAGE intent", e)
            try {
                val fallback = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                Log.d(TAG, "openCamera: trying IMAGE_CAPTURE fallback")
                startCamera(fallback)
                sendStatusToWatch("camera_opened")
            } catch (e2: Exception) {
                Log.e(TAG, "Failed to open camera (fallback)", e2)
                sendStatusToWatch("camera_open_failed")
            }
        }
    }

    private fun openVideoCamera() {
        if (switchModeInApp(toVideo = true)) return
        try {
            val intent = Intent(MediaStore.INTENT_ACTION_VIDEO_CAMERA).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            Log.d(TAG, "openVideoCamera: launching VIDEO_CAMERA intent")
            startCamera(intent)
            sendStatusToWatch("video_camera_opened")
            handler.postDelayed({ ensureVideoMode() }, settings.getCameraLaunchDelayMs().toLong())
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open video camera", e)
            sendStatusToWatch("video_open_failed")
        }
    }

    /**
     * If a camera is already open, switch photo/video mode via its mode tab instead of
     * re-sending the launch intent, which relaunches the app (and on Samsung One UI 9
     * lands back in photo mode). Returns false when the caller should launch the camera.
     */
    private fun switchModeInApp(toVideo: Boolean): Boolean {
        val root = rootInActiveWindow
        val cameraOpen = root != null && isCameraAppInForeground(root)
        root?.recycle()
        if (!cameraOpen) return false
        val mode = if (toVideo) "video" else "photo"
        Log.d(TAG, "switchModeInApp: camera already open, switching to $mode mode")
        if (!toVideo) {
            // Tapped even outside video mode so e.g. Portrait goes back to Photo
            if (clickExactLabel(photoModeLabels)) {
                sendStatusToWatch("camera_opened")
                return true
            }
            Log.d(TAG, "switchModeInApp: no photo tab found, relaunching camera instead")
            return false
        }
        if (isInVideoMode() || clickExactLabel(videoModeLabels)) {
            sendStatusToWatch("video_camera_opened")
        } else {
            Log.w(TAG, "switchModeInApp: no video mode tab found")
            captureUiDump("video mode tab not found")
            sendStatusToWatch("video_open_failed")
        }
        return true
    }

    /**
     * Some camera apps (e.g. Samsung Camera on newer One UI) ignore the VIDEO_CAMERA
     * intent and open in photo mode. If so, tap the "Video" mode tab.
     */
    private fun ensureVideoMode() {
        if (isInVideoMode()) {
            Log.d(TAG, "ensureVideoMode: already in video mode")
            return
        }
        Log.d(TAG, "ensureVideoMode: not in video mode, looking for a 'Video' mode tab")
        if (clickExactLabel(videoModeLabels)) {
            sendStatusToWatch("video_camera_opened")
        } else {
            Log.w(TAG, "ensureVideoMode: no video mode tab found")
            captureUiDump("video mode tab not found")
        }
    }

    /**
     * Click the first visible node whose content description or text matches one of
     * [labels] (case-insensitive): exactly, or followed by a separator like "Video, tab 3 of 6".
     * This avoids hitting things like "Video size" when looking for the "Video" mode tab.
     */
    private fun clickExactLabel(labels: List<String>): Boolean {
        val rootNode = rootInActiveWindow ?: return false
        val all = findAllNodes(rootNode)
        try {
            for (label in labels) {
                for (node in all) {
                    if (!node.isVisibleToUser) continue
                    val desc = node.contentDescription?.toString()?.trim()?.lowercase() ?: ""
                    val text = node.text?.toString()?.trim()?.lowercase() ?: ""
                    if (matchesLabel(desc, label) || matchesLabel(text, label)) {
                        val bounds = android.graphics.Rect()
                        node.getBoundsInScreen(bounds)
                        Log.d(TAG, "clickExactLabel: matched '$label' (desc='$desc' text='$text' id=${node.viewIdResourceName}) at $bounds")
                        return tryClickOrTap(node, bounds)
                    }
                }
            }
            return false
        } finally {
            recycleNodes(all)
            rootNode.recycle()
        }
    }

    /** Spaces are ignored, since e.g. vivo labels its mode tabs "VideoMode". */
    private fun matchesLabel(value: String, label: String): Boolean {
        val v = value.replace(" ", "")
        val l = label.replace(" ", "")
        return v == l || (v.startsWith(l) && v.getOrNull(l.length) in listOf(',', ';', '.', '('))
    }

    /**
     * Snapshot every labelled node on the current screen (package, view id, description,
     * text, class, state, bounds) and keep it for log export.
     */
    private val labelCatalog by lazy { LabelCatalog(this) }

    private fun appVersion(pkg: String): String =
        try { "v" + packageManager.getPackageInfo(pkg, 0).versionName } catch (_: Exception) { "v?" }

    private fun captureUiDump(label: String) {
        val rootNode = try { rootInActiveWindow } catch (e: Exception) { null }
        val time = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
        val sb = StringBuilder()
        if (rootNode == null) {
            sb.appendLine("--- [$time] $label: no active window ---")
        } else if (!isCameraAppInForeground(rootNode)) {
            // Don't record other apps' screen content (messages etc.) in shareable logs
            sb.appendLine("--- [$time] $label: package=${rootNode.packageName} is not a camera app, contents skipped ---")
            rootNode.recycle()
        } else {
            val all = findAllNodes(rootNode)
            sb.appendLine("--- [$time] $label: package=${rootNode.packageName} nodes=${all.size} ---")
            var i = 0
            val labels = mutableListOf<String>()
            for (node in all) {
                val desc = node.contentDescription?.toString() ?: ""
                val text = node.text?.toString() ?: ""
                val id = node.viewIdResourceName ?: ""
                if (desc.isEmpty() && text.isEmpty() && id.isEmpty() && !node.isClickable) continue
                val bounds = android.graphics.Rect()
                node.getBoundsInScreen(bounds)
                val cls = node.className?.toString()?.substringAfterLast('.') ?: ""
                val flags = buildList {
                    if (node.isClickable) add("clickable")
                    if (node.isSelected) add("selected")
                    if (node.isChecked) add("checked")
                    if (!node.isEnabled) add("disabled")
                    if (!node.isVisibleToUser) add("hidden")
                }.joinToString(",")
                sb.appendLine("  [${i++}] desc=\"$desc\" text=\"$text\" id=$id class=$cls [$flags] bounds=${bounds.toShortString()}")
                if (desc.isNotEmpty() || text.isNotEmpty() || id.isNotEmpty()) {
                    labels.add("desc=\"$desc\" text=\"$text\" id=$id class=$cls" + if (node.isClickable) " [button]" else "")
                }
            }
            val app = rootNode.packageName?.toString() ?: "unknown"
            labelCatalog.add("$app ${appVersion(app)}", lastScreen?.name?.lowercase() ?: LabelCatalog.UNKNOWN, labels)
            recycleNodes(all)
            rootNode.recycle()
        }
        val dump = sb.toString()
        synchronized(uiDumps) {
            uiDumps.addLast(dump)
            while (uiDumps.size > MAX_UI_DUMPS) uiDumps.removeFirst()
        }
    }

    /**
     * Capture: tap the shutter/record button in the current camera app.
     * If no camera app is detected, open camera in PHOTO mode first then capture.
     * Does NOT re-launch camera if already in a camera app (preserves current mode).
     */
    private fun capture() {
        Log.d(TAG, "capture: attempting to find and click shutter/record")
        withCameraOpen(afterOpening = ::captureAfterOpen, whenOpen = ::doCapture)
    }

    /** Shutter commands open the camera in photo mode first when it isn't in the foreground. */
    private fun withCameraOpen(afterOpening: (() -> Unit)? = null, whenOpen: () -> Unit) {
        val root = rootInActiveWindow
        val isCameraApp = root != null && isCameraAppInForeground(root)
        root?.recycle()
        when {
            isCameraApp -> whenOpen()
            settings.isAutoOpenCameraEnabled() -> {
                Log.d(TAG, "camera not in foreground, opening it in photo mode")
                openCamera() // Uses STILL_IMAGE_CAMERA intent = photo mode
                handler.postDelayed(afterOpening ?: whenOpen, settings.getCameraLaunchDelayMs().toLong())
            }
            else -> sendStatusToWatch("no_camera_app")
        }
    }

    private fun captureAfterOpen() {
        Log.d(TAG, "captureAfterOpen: retrying after camera open (photo priority)")

        // First try photo shutter buttons
        if (findAndClickButton(shutterDescriptions)) {
            sendStatusToWatch("captured")
            return
        }

        // Camera might have opened in video mode despite STILL_IMAGE intent.
        // Check if we see record buttons but no shutter — means we're in video mode.
        // Try to switch to photo mode by clicking the photo mode tab.
        Log.d(TAG, "captureAfterOpen: no shutter found, checking if in video mode")
        if (isInVideoMode()) {
            Log.d(TAG, "captureAfterOpen: detected video mode, switching to photo")
            if (switchToPhotoMode()) {
                // Wait for mode switch, then try capture again
                handler.postDelayed({
                    Log.d(TAG, "captureAfterOpen: retrying capture after mode switch")
                    if (findAndClickButton(shutterDescriptions)) {
                        sendStatusToWatch("captured")
                    } else if (settings.isShutterFallbackEnabled()) {
                        tapShutterFallback()
                    } else {
                        sendStatusToWatch("shutter_not_found")
                    }
                }, MODE_SWITCH_DELAY_MS)
                return
            }
        }

        // Fallback
        if (settings.isShutterFallbackEnabled()) {
            Log.d(TAG, "captureAfterOpen: trying fallback tap")
            tapShutterFallback()
        } else {
            sendStatusToWatch("shutter_not_found")
        }
    }

    private enum class CameraScreen {
        PHOTO, VIDEO, RECORDING, PAUSED;

        val isRecording get() = this == RECORDING || this == PAUSED
    }

    private fun hasNodeWithText(root: AccessibilityNodeInfo, labels: List<String>): Boolean =
        labels.any { label ->
            val nodes = root.findAccessibilityNodeInfosByText(label)
            val found = nodes.isNotEmpty()
            for (node in nodes) node.recycle()
            found
        }

    /**
     * Reads the camera's mode off the screen. Recording is checked first, since Samsung's
     * snapshot button while recording is labelled "Capture" and looks like a photo shutter.
     */
    private fun readCameraScreen(existingRoot: AccessibilityNodeInfo? = null): CameraScreen? {
        val root = existingRoot ?: rootInActiveWindow ?: return null
        val screen = when {
            hasNodeWithText(root, stopRecordingDescriptions) ->
                if (hasNodeWithText(root, resumeLabels)) CameraScreen.PAUSED else CameraScreen.RECORDING
            hasNodeWithText(root, startRecordingDescriptions) -> CameraScreen.VIDEO
            // A recording timer with no stop button is a start/stop animation, and its "Capture" isn't a shutter
            hasNodeWithText(root, recordingTimeLabels) -> null
            // Apps without those labels: a record button and no shutter means video
            hasNodeWithText(root, recordDescriptions) && !hasNodeWithText(root, shutterDescriptions) ->
                CameraScreen.VIDEO
            hasNodeWithText(root, shutterDescriptions) -> CameraScreen.PHOTO
            // Half-drawn screens mid-animation, unknown rather than photo
            else -> null
        }
        if (existingRoot == null) root.recycle()
        return screen
    }

    private fun isInVideoMode(existingRoot: AccessibilityNodeInfo? = null): Boolean =
        readCameraScreen(existingRoot).let { it != null && it != CameraScreen.PHOTO }

    /**
     * Try to switch from video mode to photo mode by clicking a "Photo" mode tab/button.
     */
    private fun switchToPhotoMode(): Boolean {
        Log.d(TAG, "switchToPhotoMode: looking for photo mode button")
        if (findAndClickButton(photoModeDescriptions)) {
            Log.d(TAG, "switchToPhotoMode: clicked photo mode button")
            isRecording = false
            sendStatusToWatch("photo_mode")
            return true
        }
        Log.d(TAG, "switchToPhotoMode: no photo mode button found")
        return false
    }

    /** A still taken mid-recording. Only clicks while recording, so it can't hit the real shutter. */
    private fun videoSnap() {
        if (readCameraScreen()?.isRecording == true && clickExactLabel(snapshotLabels)) {
            sendStatusToWatch("snap_taken")
        } else {
            sendStatusToWatch("snap_not_found")
        }
    }

    /** Pauses a running recording or resumes a paused one, only while a stop button is on screen. */
    private fun togglePause() {
        val status = when (readCameraScreen()) {
            CameraScreen.RECORDING -> if (clickExactLabel(pauseLabels)) "recording_paused" else null
            CameraScreen.PAUSED -> if (clickExactLabel(resumeLabels)) "recording_resumed" else null
            else -> null
        }
        sendStatusToWatch(status ?: "pause_not_found")
    }

    /** Burst and preview only work on photos, so in video they fall back to a plain shutter press. */
    private fun inPhotoModeOrShutter(photoAction: () -> Unit) {
        if (isInVideoMode()) doCapture() else photoAction()
    }

    private fun doCapture() {
        val screen = readCameraScreen()
        Log.d(TAG, "doCapture: screen=$screen")
        when (screen) {
            CameraScreen.RECORDING, CameraScreen.PAUSED -> if (findAndClickButton(stopRecordingDescriptions)) {
                isRecording = false
                sendStatusToWatch("recording_stopped")
                return
            }
            CameraScreen.VIDEO -> if (findAndClickButton(startRecordingDescriptions)) {
                isRecording = true
                sendStatusToWatch("recording_started")
                return
            }
            else -> {}
        }
        // Apps without clear start/stop labels: if currently recording, stop it first
        if (isRecording) {
            if (findAndClickButton(recordDescriptions)) {
                isRecording = false
                sendStatusToWatch("recording_stopped")
                return
            }
            // No stop button on screen, so it was stopped or left on the phone
            Log.d(TAG, "doCapture: no stop button, recording already ended")
            isRecording = false
        }
        // Try photo shutter buttons FIRST — camera apps may have "record"
        // nodes even in photo mode, so we must prioritize shutter
        if (findAndClickButton(shutterDescriptions)) {
            sendStatusToWatch("captured")
            return
        }
        // Then try record/stop button (for video mode or stopping recording)
        if (findAndClickButton(recordDescriptions)) {
            isRecording = true
            sendStatusToWatch("recording_started")
            return
        }
        // Fallback: tap the shutter/record button position on screen
        if (settings.isShutterFallbackEnabled()) {
            Log.d(TAG, "doCapture: shutter/record not found by description, trying fallback tap")
            tapShutterFallback()
        } else {
            Log.d(TAG, "doCapture: shutter/record not found and fallback disabled")
            sendStatusToWatch("shutter_not_found")
        }
    }

    private fun isCameraAppInForeground(root: AccessibilityNodeInfo): Boolean {
        // Other apps (YouTube, chats, quick settings) also contain words like "video" or "switch"
        val pkg = root.packageName?.toString() ?: return false
        if (pkg !in installedCameraPackages(this)) return false
        // Check if any shutter/capture-like button exists in the current window
        for (desc in shutterDescriptions) {
            val nodes = root.findAccessibilityNodeInfosByText(desc)
            if (nodes.isNotEmpty()) {
                for (node in nodes) node.recycle()
                return true
            }
        }
        // Also check for video record buttons
        for (desc in recordDescriptions + videoDescriptions) {
            val nodes = root.findAccessibilityNodeInfosByText(desc)
            if (nodes.isNotEmpty()) {
                for (node in nodes) node.recycle()
                return true
            }
        }
        // Check for flash button (indicates camera app)
        for (desc in flashDescriptions) {
            val nodes = root.findAccessibilityNodeInfosByText(desc)
            if (nodes.isNotEmpty()) {
                for (node in nodes) node.recycle()
                return true
            }
        }
        // Check for switch camera button
        for (desc in switchCameraDescriptions) {
            val nodes = root.findAccessibilityNodeInfosByText(desc)
            if (nodes.isNotEmpty()) {
                for (node in nodes) node.recycle()
                return true
            }
        }
        return false
    }

    private fun switchCamera() {
        if (findAndClickButton(switchCameraDescriptions)) {
            sendStatusToWatch("camera_switched")
        } else {
            // Dump all visible nodes to help debug unsupported camera apps
            dumpVisibleNodes("switchCamera")
            sendStatusToWatch("switch_not_found")
        }
    }

    /**
     * Log all visible clickable nodes in the current window for debugging.
     * Helps identify button descriptions on unsupported camera apps.
     */
    private fun dumpVisibleNodes(context: String) {
        val rootNode = rootInActiveWindow ?: return
        val allNodes = findAllNodes(rootNode)
        Log.d(TAG, "=== VISIBLE NODES ($context) ===")
        for (node in allNodes) {
            if (node.isVisibleToUser) {
                val desc = node.contentDescription?.toString() ?: ""
                val text = node.text?.toString() ?: ""
                val cls = node.className?.toString() ?: ""
                val clickable = node.isClickable
                if (desc.isNotEmpty() || text.isNotEmpty()) {
                    Log.d(TAG, "  desc=\"$desc\" text=\"$text\" class=$cls clickable=$clickable")
                }
            }
        }
        Log.d(TAG, "=== END NODES ===")
        recycleNodes(allNodes)
        rootNode.recycle()
    }

    /**
     * Zoom in or out by performing a pinch gesture on screen.
     * Uses two-finger spread (zoom in) or pinch (zoom out).
     */
    private fun getScreenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val bounds = wm.currentWindowMetrics.bounds
            Pair(bounds.width(), bounds.height())
        } else {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getMetrics(metrics)
            Pair(metrics.widthPixels, metrics.heightPixels)
        }
    }

    private fun zoom(zoomIn: Boolean, steps: Int = 1) {
        if (zoomInFlight) {
            pendingZoomSteps += if (zoomIn) steps else -steps
            Log.d(TAG, "zoom: queued, pending=$pendingZoomSteps")
            return
        }
        zoomInFlight = true
        val (screenWidth, screenHeight) = getScreenSize()
        val centerX = screenWidth / 2f
        val centerY = screenHeight / 2f
        val baseOffset = screenWidth * ZOOM_BASE_OFFSET_FRACTION
        val offset = minOf(
            baseOffset * steps.coerceIn(1, ZOOM_MAX_STEPS),
            screenWidth * ZOOM_MAX_OFFSET_FRACTION
        )
        val duration = ZOOM_GESTURE_DURATION_MS

        // Zoom in = spread outward, zoom out = pinch inward
        val startOffset = if (zoomIn) offset / 2 else offset
        val endOffset = if (zoomIn) offset else offset / 2

        val path1 = Path().apply {
            moveTo(centerX - startOffset, centerY)
            lineTo(centerX - endOffset, centerY)
        }
        val path2 = Path().apply {
            moveTo(centerX + startOffset, centerY)
            lineTo(centerX + endOffset, centerY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path1, 0, duration))
            .addStroke(GestureDescription.StrokeDescription(path2, 0, duration))
            .build()
        val label = if (zoomIn) "in" else "out"
        Log.d(TAG, "zoom: $label steps=$steps offset=$offset")
        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                Log.d(TAG, "Zoom $label gesture completed")
                flushPendingZoom()
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                Log.w(TAG, "Zoom $label gesture cancelled")
                flushPendingZoom()
            }
        }, null)
        if (!dispatched) {
            Log.w(TAG, "Zoom $label gesture not dispatched")
            zoomInFlight = false
            pendingZoomSteps = 0
        }
    }

    private fun flushPendingZoom() {
        zoomInFlight = false
        val pending = pendingZoomSteps
        pendingZoomSteps = 0
        if (pending != 0) zoom(zoomIn = pending > 0, steps = kotlin.math.abs(pending))
    }

    private fun toggleFlash() {
        // Samsung camera (and many others) use icon-only flash buttons that don't
        // expose useful text to accessibility. Strategy:
        // 1. Try accessibility click on the main flash button to open submenu
        // 2. After submenu opens, find submenu options by their node bounds
        //    (leftmost = off, rightmost = on) — no hardcoded coords
        Log.d(TAG, "toggleFlash: flashOn=$flashOn")
        flashAttemptAt = System.currentTimeMillis()
        flashBlocked = false

        // Dump nodes only in debug builds
        if (BuildConfig.DEBUG) dumpVisibleNodes()

        // Try accessibility-based approach
        if (tryAccessibilityFlashToggle()) {
            return
        }

            // If accessibility matching totally failed, try findAndClickButton with flash descriptions
            Log.d(TAG, "toggleFlash: specific flash matching failed, trying broad search")
            if (findAndClickButton(flashDescriptions)) {
                flashSubmenuRetries = 0
                handler.postDelayed({ selectFlashSubmenuOption() }, settings.getFlashSubmenuDelayMs().toLong())
            return
        }

        Log.d(TAG, "toggleFlash: no flash button found at all")
        sendStatusToWatch("flash_not_found")
    }

    /**
     * Try to toggle flash using accessibility node matching.
     * Returns true if we found and clicked something.
     */
    private fun tryAccessibilityFlashToggle(): Boolean {
        val rootNode = rootInActiveWindow ?: return false

        // Search all clickable nodes for flash-related content descriptions
        val clickable = findClickableNodes(rootNode)
        for (node in clickable) {
            val contentDesc = node.contentDescription?.toString()?.lowercase() ?: ""

            // Match nodes whose contentDescription is specifically about flash
            // (e.g. "Flash", "Flash off", "Flash on", "Flash auto")
            // but NOT "Motion photo" or similar
            if (contentDesc.contains("flash") && !contentDesc.contains("motion")) {
                if (node.isVisibleToUser) {
                    val result = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    if (result) {
                        Log.d(TAG, "Accessibility: clicked flash node: '$contentDesc'")
                        recycleNodes(clickable)
                        rootNode.recycle()

                        // After clicking, wait for submenu and try to select on/off
                        flashSubmenuRetries = 0
                        handler.postDelayed({
                            selectFlashSubmenuOption()
                        }, settings.getFlashSubmenuDelayMs().toLong())
                        return true
                    }
                }
            }
        }

        recycleNodes(clickable)
        rootNode.recycle()
        return false
    }

    /**
     * After the flash submenu opens, find and click the on or off option.
     * Samsung camera uses text field like BACK_FLASH_OFF, BACK_FLASH_ON,
     * FRONT_FLASH_OFF, FRONT_FLASH_ON to identify flash submenu items.
     * All items share desc='Flash', so we must check the text field.
     */
    private var flashSubmenuRetries = 0
    private var flashAttemptAt = 0L
    private var flashBlocked = false

    private fun selectFlashSubmenuOption() {
        if (flashBlocked) {
            Log.d(TAG, "Flash refused by the camera, leaving it as is")
            flashSubmenuRetries = 0
            return
        }
        if (BuildConfig.DEBUG) dumpVisibleNodes()

        val rootNode = rootInActiveWindow ?: run {
            flashOn = !flashOn
            sendStatusToWatch(if (flashOn) "flash_on" else "flash_off")
            return
        }

        val allNodes = findAllNodes(rootNode)
        val wantOn = !flashOn  // If flash is currently off, we want to turn it on
        val screenHeight = resources.displayMetrics.heightPixels

        data class FlashNode(val node: AccessibilityNodeInfo, val desc: String, val text: String, val bounds: android.graphics.Rect)

        // Strategy 1 (Samsung-specific): Match on text field containing FLASH_OFF / FLASH_ON
        // Samsung camera sets text like "BACK_FLASH_OFF", "BACK_FLASH_ON", "FRONT_FLASH_OFF", etc.
        val targetText = if (wantOn) "FLASH_ON" else "FLASH_OFF"
        for (node in allNodes) {
            val text = node.text?.toString() ?: ""
            if (text.contains(targetText)) {
                val bounds = android.graphics.Rect()
                node.getBoundsInScreen(bounds)
                Log.d(TAG, "Flash submenu (text match): found '$text' at $bounds, trying click/tap")
                if (tryClickOrTap(node, bounds)) {
                    flashOn = wantOn
                    sendStatusToWatch(if (flashOn) "flash_on" else "flash_off")
                    recycleNodes(allNodes)
                    rootNode.recycle()
                    return
                }
            }
        }

        // Strategy 2: Exact match on contentDescription containing "flash on"/"flash off"
        val targetPhrase = if (wantOn) "flash on" else "flash off"
        for (node in allNodes) {
            val contentDesc = node.contentDescription?.toString()?.lowercase() ?: ""
            if (contentDesc.contains(targetPhrase) && !contentDesc.contains("motion") && node.isVisibleToUser) {
                val bounds = android.graphics.Rect()
                node.getBoundsInScreen(bounds)
                Log.d(TAG, "Flash submenu (desc match): found '$contentDesc' at $bounds")
                if (tryClickOrTap(node, bounds)) {
                    flashOn = wantOn
                    sendStatusToWatch(if (flashOn) "flash_on" else "flash_off")
                    recycleNodes(allNodes)
                    rootNode.recycle()
                    return
                }
            }
        }

        // Strategy 2b (vivo): menu items read "Selected X" / "Not selected X"
        val menuOptions = allNodes.filter { it.isVisibleToUser }.mapNotNull { node ->
            val desc = node.contentDescription?.toString()?.trim()?.lowercase() ?: return@mapNotNull null
            val name = when {
                desc.startsWith("not selected ") -> desc.removePrefix("not selected ")
                desc.startsWith("selected ") -> desc.removePrefix("selected ")
                else -> return@mapNotNull null
            }
            name to node
        }
        val wanted = if (wantOn) flashOnOptions else listOf("off")
        val option = wanted.firstNotNullOfOrNull { want -> menuOptions.firstOrNull { it.first == want } }
        if (option != null) {
            val bounds = android.graphics.Rect()
            option.second.getBoundsInScreen(bounds)
            Log.d(TAG, "Flash submenu (menu item): found '${option.first}' at $bounds")
            if (tryClickOrTap(option.second, bounds)) {
                flashOn = wantOn
                sendStatusToWatch(if (flashOn) "flash_on" else "flash_off")
                recycleNodes(allNodes)
                rootNode.recycle()
                return
            }
        }

        // Strategy 3: Position-based — collect flash submenu nodes in top area, sort by X
        val flashNodes = mutableListOf<FlashNode>()
        for (node in allNodes) {
            val contentDesc = node.contentDescription?.toString()?.lowercase() ?: ""
            val text = node.text?.toString()?.lowercase() ?: ""
            if (contentDesc.contains("motion") || text.contains("motion")) continue
            if (!node.isVisibleToUser) continue

            val bounds = android.graphics.Rect()
            node.getBoundsInScreen(bounds)
            // Submenu appears below the main toolbar — look for nodes in top 30%
            if (bounds.top >= screenHeight * FLASH_SUBMENU_SCREEN_TOP_FRACTION) continue
            if (bounds.width() < FLASH_SUBMENU_MIN_NODE_SIZE || bounds.height() < FLASH_SUBMENU_MIN_NODE_SIZE) continue

            // Must contain "flash" in desc or text, or be a standalone on/off/auto
            val isFlashOption = contentDesc.contains("flash") || text.contains("flash")
                    || contentDesc == "off" || contentDesc == "on" || contentDesc == "auto"
            if (isFlashOption) {
                flashNodes.add(FlashNode(node, contentDesc, text, bounds))
                Log.d(TAG, "Flash candidate: desc='$contentDesc' text='$text' bounds=$bounds")
            }
        }

        // Filter out the main flash button (it's in the top toolbar row, y < 200 typically)
        // Submenu items appear below the main toolbar
        val submenuNodes = flashNodes.filter { it.bounds.top > FLASH_SUBMENU_TOOLBAR_THRESHOLD }
        val candidates = if (submenuNodes.size >= 2) submenuNodes else flashNodes

        if (candidates.size >= 2) {
            val sorted = candidates.sortedBy { it.bounds.left }
            val target = if (wantOn) sorted.last() else sorted.first()
            Log.d(TAG, "Flash submenu (position): picking '${target.desc}' text='${target.text}' (want ${if (wantOn) "on" else "off"})")
            if (tryClickOrTap(target.node, target.bounds)) {
                flashOn = wantOn
                sendStatusToWatch(if (flashOn) "flash_on" else "flash_off")
                recycleNodes(allNodes)
                rootNode.recycle()
                return
            }
        }

        // No submenu found — retry once with longer delay (submenu may not have rendered yet)
        recycleNodes(allNodes)
        rootNode.recycle()
        if (flashSubmenuRetries < FLASH_SUBMENU_MAX_RETRIES) {
            flashSubmenuRetries++
            Log.d(TAG, "Flash submenu not found, retrying (attempt $flashSubmenuRetries)")
            handler.postDelayed({ selectFlashSubmenuOption() }, FLASH_SUBMENU_RETRY_DELAY_MS)
            return
        }

        // No menu: trust the button's own state text if it has one (Samsung's torch in video),
        // otherwise assume the click toggled it, as one-tap flash buttons do
        flashSubmenuRetries = 0
        val shown = rootInActiveWindow?.let { root -> flashStateOf(readFlashButtonText(root)).also { root.recycle() } }
        flashOn = shown ?: !flashOn
        Log.d(TAG, "No flash submenu, ${if (shown != null) "button shows" else "assuming toggle"} -> flash ${if (flashOn) "on" else "off"}")
        sendStatusToWatch(if (flashOn) "flash_on" else "flash_off")
    }

    /**
     * Try to activate a node: first by accessibility click, then parent click, then gesture tap.
     */
    private fun tryClickOrTap(node: AccessibilityNodeInfo, bounds: android.graphics.Rect): Boolean {
        // Try direct click
        if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            Log.d(TAG, "tryClickOrTap: direct click succeeded")
            return true
        }
        // Try parent click
        val parent = node.parent
        if (parent != null) {
            if (parent.isClickable && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                Log.d(TAG, "tryClickOrTap: parent click succeeded")
                parent.recycle()
                return true
            }
            parent.recycle()
        }
        // Gesture tap at node center
        Log.d(TAG, "tryClickOrTap: gesture tap at (${bounds.centerX()}, ${bounds.centerY()})")
        tapAtPosition(bounds.centerX().toFloat(), bounds.centerY().toFloat()) {}
        return true  // Assume gesture will work
    }

    /**
     * Tap a specific screen position using a gesture.
     * Uses the node's own reported bounds — no hardcoded coordinates.
     */
    private fun tapAtPosition(x: Float, y: Float, onComplete: () -> Unit) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, settings.getGestureTapDurationMs().toLong()))
            .build()

        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                Log.d(TAG, "Tap gesture completed at ($x, $y)")
                onComplete()
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                Log.w(TAG, "Tap gesture cancelled at ($x, $y)")
            }
        }, null)
    }

    /**
     * Dump all visible clickable nodes to logcat for debugging.
     */
    private fun dumpVisibleNodes() {
        val rootNode = rootInActiveWindow ?: run {
            Log.d(TAG, "dumpVisibleNodes: no active window")
            return
        }
        val clickable = findClickableNodes(rootNode)
        Log.d(TAG, "=== VISIBLE CLICKABLE NODES (${clickable.size}) ===")
        for ((i, node) in clickable.withIndex()) {
            val contentDesc = node.contentDescription?.toString() ?: "(none)"
            val text = node.text?.toString() ?: "(none)"
            val className = node.className?.toString() ?: "(none)"
            val bounds = android.graphics.Rect()
            node.getBoundsInScreen(bounds)
            Log.d(TAG, "  [$i] class=$className desc='$contentDesc' text='$text' bounds=$bounds visible=${node.isVisibleToUser}")
        }
        Log.d(TAG, "=== END NODES ===")
        recycleNodes(clickable)
        rootNode.recycle()
    }

    /**
     * Dump ALL nodes (clickable or not) to logcat for debugging flash submenu.
     */
    private fun dumpAllNodes(label: String = "dumpAllNodes") {
        val rootNode = rootInActiveWindow ?: run {
            Log.d(TAG, "$label: no active window")
            return
        }
        val all = findAllNodes(rootNode)
        Log.d(TAG, "=== $label: ALL NODES (${all.size}) ===")
        for ((i, node) in all.withIndex()) {
            val bounds = android.graphics.Rect()
            node.getBoundsInScreen(bounds)
            val contentDesc = node.contentDescription?.toString() ?: "(none)"
            val text = node.text?.toString() ?: "(none)"
            val className = node.className?.toString() ?: "(none)"
            Log.d(TAG, "  [$i] class=$className desc='$contentDesc' text='$text' bounds=$bounds clickable=${node.isClickable} visible=${node.isVisibleToUser}")
        }
        Log.d(TAG, "=== END $label ===")
        recycleNodes(all)
        rootNode.recycle()
    }

    private fun findAndClickButton(descriptions: List<String>): Boolean {
        val rootNode = rootInActiveWindow ?: return false

        // Search by content description
        for (desc in descriptions) {
            val nodes = rootNode.findAccessibilityNodeInfosByText(desc)
            for (node in nodes) {
                if (node.isClickable && node.isVisibleToUser) {
                    val result = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    if (result) {
                        noteClick("Clicked button matching '$desc': desc='${node.contentDescription}' text='${node.text}' id=${node.viewIdResourceName}")
                        node.recycle()
                        rootNode.recycle()
                        return true
                    }
                }
                node.recycle()
            }
        }

        // Search clickable nodes and check content description with fuzzy matching
        val clickable = findClickableNodes(rootNode)
        for (node in clickable) {
            val contentDesc = node.contentDescription?.toString()?.lowercase() ?: ""
            val text = node.text?.toString()?.lowercase() ?: ""
            for (desc in descriptions) {
                if (contentDesc.contains(desc) || text.contains(desc)) {
                    val result = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    if (result) {
                        noteClick("Clicked node containing '$desc': desc='${node.contentDescription}' text='${node.text}' id=${node.viewIdResourceName}")
                        recycleNodes(clickable)
                        rootNode.recycle()
                        return true
                    }
                }
            }
        }

        // Also try clicking parent of matching non-clickable nodes
        for (desc in descriptions) {
            val nodes = rootNode.findAccessibilityNodeInfosByText(desc)
            for (node in nodes) {
                val parent = node.parent
                if (parent != null && parent.isClickable) {
                    val result = parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    if (result) {
                        noteClick("Clicked parent of node with text: $desc")
                        parent.recycle()
                        node.recycle()
                        rootNode.recycle()
                        return true
                    }
                    parent.recycle()
                }
                node.recycle()
            }
        }

        recycleNodes(clickable)
        rootNode.recycle()
        return false
    }

    private fun findClickableNodes(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        if (node.isClickable) {
            result.add(AccessibilityNodeInfo.obtain(node))
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            result.addAll(findClickableNodes(child))
            child.recycle()
        }
        return result
    }

    /**
     * Find ALL nodes in the accessibility tree (clickable or not).
     * Samsung camera submenu items may not report as clickable.
     */
    private fun findAllNodes(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        result.add(AccessibilityNodeInfo.obtain(node))
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            result.addAll(findAllNodes(child))
            child.recycle()
        }
        return result
    }

    private fun recycleNodes(nodes: List<AccessibilityNodeInfo>) {
        for (node in nodes) {
            try {
                node.recycle()
            } catch (e: Exception) {
                // Already recycled
            }
        }
    }

    private fun tapShutterFallback() {
        val (screenWidth, screenHeight) = getScreenSize()
        val x = screenWidth / 2f
        val fallbackPercent = settings.getShutterFallbackPosition() / 100f
        val y = screenHeight * fallbackPercent

        val path = Path().apply {
            moveTo(x, y)
        }

        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, settings.getGestureTapDurationMs().toLong()))
            .build()

        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                Log.d(TAG, "Tap gesture completed at ($x, $y)")
                sendStatusToWatch("captured")
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                Log.d(TAG, "Tap gesture cancelled")
                sendStatusToWatch("capture_failed")
            }
        }, null)
    }

    private fun previewCapture() {
        val previousId = runCatching { latestImage()?.id }.getOrElse { failPreview(it); return }
        // DATE_TAKEN can be second-precision, so compare from the start of the current second
        val takenSince = System.currentTimeMillis() / MS_PER_SECOND * MS_PER_SECOND
        doCapture()
        sendStatusToWatch("preview_capturing")
        // The camera saves the photo asynchronously, so wait until a newer image shows up.
        // An earlier shot can land first, so skip images taken before this capture.
        val deadline = System.currentTimeMillis() + PREVIEW_TIMEOUT_MS
        var fallbackId: Long? = null
        val poll = object : Runnable {
            override fun run() {
                val latest = runCatching { latestImage() }.getOrElse { failPreview(it); return }
                if (latest != null && latest.id != previousId) {
                    val takenMs = latest.takenMs
                    if (takenMs == null || takenMs >= takenSince) {
                        sendPreviewToWatch(latest.id)
                        return
                    }
                    fallbackId = latest.id
                }
                if (System.currentTimeMillis() < deadline) {
                    handler.postDelayed(this, PREVIEW_POLL_MS)
                    return
                }
                val fallback = fallbackId
                if (fallback != null) {
                    // DATE_TAKEN may be off (e.g. bad EXIF time zone), so still show the newest new image
                    Log.w(TAG, "previewCapture: no image taken after $takenSince, using newest new image $fallback")
                    sendPreviewToWatch(fallback)
                } else {
                    Log.w(TAG, "previewCapture: no new image within ${PREVIEW_TIMEOUT_MS}ms (latest=${latest?.id})")
                    sendStatusToWatch("preview_failed")
                }
            }
        }
        handler.postDelayed(poll, PREVIEW_POLL_MS)
    }

    private fun failPreview(e: Throwable) {
        Log.e(TAG, "previewCapture: MediaStore query failed", e)
        sendStatusToWatch("preview_failed")
    }

    private data class LatestImage(val id: Long, val takenMs: Long?)

    private fun latestImage(): LatestImage? {
        val projection = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.ImageColumns.DATE_TAKEN)
        val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC, ${MediaStore.Images.Media._ID} DESC"
        val cursor = contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection, null, null, sortOrder
        )
        if (cursor == null) {
            Log.e(TAG, "latestImage: cursor is null - permission denied?")
            return null
        }
        return cursor.use {
            if (!it.moveToFirst()) return null
            val taken = it.getColumnIndexOrThrow(MediaStore.Images.ImageColumns.DATE_TAKEN)
            LatestImage(
                id = it.getLong(it.getColumnIndexOrThrow(MediaStore.Images.Media._ID)),
                takenMs = if (it.isNull(taken)) null else it.getLong(taken).takeIf { ms -> ms > 0 }
            )
        }
    }

    private fun imageOrientation(id: Long): Int {
        val cursor = contentResolver.query(
            ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id),
            arrayOf(MediaStore.Images.ImageColumns.ORIENTATION), null, null, null
        ) ?: return 0
        return cursor.use { if (it.moveToFirst()) it.getInt(0) else 0 }
    }

    private fun sendPreviewToWatch(id: Long) {
        try {
            val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
            Log.d(TAG, "sendPreviewToWatch: latest image uri=$uri")

            val inputStream = contentResolver.openInputStream(uri)
            val options = BitmapFactory.Options().apply { inSampleSize = PREVIEW_IN_SAMPLE_SIZE }
            val bitmap = BitmapFactory.decodeStream(inputStream, null, options)
            inputStream?.close()

            if (bitmap == null) {
                sendStatusToWatch("preview_failed")
                return
            }
            val maxDim = maxOf(bitmap.width, bitmap.height)
            val scale = PREVIEW_MAX_DIMENSION / maxDim
            // BitmapFactory ignores EXIF orientation, so apply it from MediaStore
            val matrix = Matrix().apply {
                postScale(scale, scale)
                postRotate(imageOrientation(id).toFloat())
            }
            val resized = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)

            val baos = ByteArrayOutputStream()
            resized.compress(Bitmap.CompressFormat.JPEG, PREVIEW_JPEG_QUALITY, baos)
            val imageBytes = baos.toByteArray()

            val request = PutDataMapRequest.create(PATH_PREVIEW).apply {
                dataMap.putByteArray("image", imageBytes)
                dataMap.putString("uri", uri.toString())
                dataMap.putLong("timestamp", System.currentTimeMillis())
            }.asPutDataRequest().setUrgent()
            Wearable.getDataClient(this).putDataItem(request)

            sendStatusToWatch("preview_ready")
            bitmap.recycle()
            resized.recycle()
            Log.d(TAG, "Preview sent to watch: ${imageBytes.size} bytes")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send preview", e)
            sendStatusToWatch("preview_failed")
        }
    }

    private fun deletePreview(uriStr: String) {
        try {
            val intent = Intent(this, DeletePhotoActivity::class.java).apply {
                putExtra(DeletePhotoActivity.EXTRA_URI, uriStr)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch delete activity", e)
            sendStatusToWatch("preview_delete_failed")
        }
    }

    private fun openGallery() {
        isRecording = false
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                type = "image/*"
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            sendStatusToWatch("gallery_opened")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open gallery", e)
            sendStatusToWatch("gallery_failed")
        }
    }

    private fun burstCapture() {
        if (burstCancelled) return
        val burstCount = settings.getBurstCount()
        sendStatusToWatch("burst_$burstCount")
        burstCaptureNext(1, burstCount, retries = 0)
    }

    private fun cancelBurst() {
        burstCancelled = true
        burstNextShot?.let { handler.removeCallbacks(it) }
        burstNextShot = null
        sendStatusToWatch("burst_cancelled")
        Log.d(TAG, "Burst capture cancelled")
    }

    private fun burstCaptureNext(current: Int, total: Int, retries: Int) {
        if (burstCancelled || current > total) return
        // Try to click the shutter button
        val clicked = findAndClickButton(shutterDescriptions)
        if (clicked) {
            sendStatusToWatch("burst_${current}_of_$total")
            Log.d(TAG, "burstCapture: shot $current/$total taken")
            // Wait before next shot to let camera process
            val interval = when (flashOn) {
                true -> BURST_CAPTURE_FLASH_INTERVAL_MS
                false -> BURST_CAPTURE_INTERVAL_MS
            }
            scheduleBurstShot(interval) { burstCaptureNext(current + 1, total, retries = 0) }
        } else if (retries < BURST_SHUTTER_MAX_RETRIES) {
            // Shutter not found yet, retry after a short delay (up to 2s)
            Log.d(TAG, "burstCapture: shutter not found for shot $current, retrying...")
            scheduleBurstShot(BURST_SHUTTER_RETRY_DELAY_MS) { burstCaptureNext(current, total, retries + 1) }
        } else {
            Log.w(TAG, "burstCapture: shutter not found for shot $current after 2s, giving up")
            sendStatusToWatch("shutter_not_found")
        }
    }

    /** Kept so a cancel only drops the burst's next shot, not other pending work. */
    private fun scheduleBurstShot(delayMs: Long, shot: () -> Unit) {
        val next = Runnable(shot)
        burstNextShot = next
        handler.postDelayed(next, delayMs)
    }

    /** The tile's timer button. The remote's timer runs on the watch. */
    private fun captureWithTimer() {
        sendStatusToWatch("timer_${TILE_TIMER_SECONDS}s")
        handler.postDelayed({ capture() }, TILE_TIMER_SECONDS * MS_PER_SECOND)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                "Service Status",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Notifications about the Camera Remote accessibility service"
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun showServiceStoppedNotification() {
        try {
            val intent = Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
            val pendingIntent = PendingIntent.getActivity(
                this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Camera Remote")
                .setContentText("Accessibility service stopped. Tap to re-enable.")
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .build()
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to show service stopped notification", e)
        }
    }

    private fun cancelServiceNotification() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIFICATION_ID)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to cancel notification", e)
        }
    }

    private fun noteClick(message: String) {
        Log.d(TAG, message)
        recordHistory("  $message")
    }

    private fun sendStatusToWatch(status: String) {
        recordHistory("  -> status $status")
        Wearable.getNodeClient(this).connectedNodes.addOnSuccessListener { nodes ->
            for (node in nodes) {
                messageClient.sendMessage(
                    node.id,
                    PATH_STATUS,
                    status.toByteArray()
                ).addOnSuccessListener {
                    Log.d(TAG, "Status '$status' sent to watch ${node.displayName}")
                }.addOnFailureListener { e ->
                    Log.e(TAG, "Failed to send status to watch", e)
                }
            }
        }
    }
}
