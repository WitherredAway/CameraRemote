# Camera Remote

**Control your phone's camera from your Wear OS watch, or just double pinch your watch hand to take the shot.** Photos, video, timer, burst, flash, flip, bezel zoom and photo preview. Works with any camera app.

Made with help from [Devin AI](https://devin.ai).

---

<p align="center">
  <a href="https://ko-fi.com/wthrr"><img src="https://img.shields.io/badge/Support%20Me-Ko--fi-FF5E5B?style=for-the-badge&logo=ko-fi&logoColor=white" alt="Ko-fi" /></a>
  <a href="https://discord.gg/gK6wQywwzb"><img src="https://img.shields.io/badge/Join-Discord-5865F2?style=for-the-badge&logo=discord&logoColor=white" alt="Discord" /></a>
</p>

> **[v2.0.0 is out!](https://github.com/WitherredAway/CameraRemote/releases/tag/v2.0.0)**
> - **Double pinch to shoot**, with optional calibration
> - **Timer, burst and preview toggles**, plus a cancellable countdown with a beep
> - **Pause/resume and snap photo** while recording video
> - **The watch follows the phone**: photo, video, recording and flash changes made on the phone show up on the watch
> - **Hold any button** to see its name

---

## Double pinch to shoot

Tap your thumb and index finger together twice on your watch hand, and the phone takes the shot. No reaching for the screen, no phone in reach.

1. Turn it on with the hand button on the remote (green when on, stays on)
2. Double pinch, and it presses the shutter like a tap would, timer and all
3. Optional: calibrate it to your wrist from the watch's help (?) page

<table>
  <tr>
    <td align="center"><img src="docs/images/remote-photo.png" width="220" alt="Remote in photo mode"/></td>
    <td align="center"><img src="docs/images/remote-countdown.png" width="220" alt="Remote counting down"/></td>
    <td align="center"><img src="docs/images/remote-recording.png" width="220" alt="Remote while recording"/></td>
  </tr>
  <tr>
    <td align="center">Ready, pinch on</td>
    <td align="center">Countdown, tap × to cancel</td>
    <td align="center">Recording, with snap and pause</td>
  </tr>
</table>

---

## Why?

Most camera remote apps implement their own camera, so you lose the features, processing and quality of your phone's camera app. CameraRemote controls **your existing camera app** via an AccessibilityService, so you get the full native camera from your wrist.

Perfect for group photos, tripod shots, vlogging, or any time your phone is out of reach.

---

## Features

### Hands-free
- **Double pinch** — press the shutter with a double pinch, with per-wrist calibration
- **Back button** — the watch back button is a shutter too
- **Timer** — off / 3 / 5 / 10s, with a loud beep each second at alarm volume (Beep on Countdown in phone settings)

### Shooting
- **Any camera app** — finds buttons by their labels, not screen coordinates
- **Opens the camera** — any shutter press opens the camera first if it isn't up
- **Burst** — toggle it on and the shutter fires a burst
- **Preview** — toggle it on to see each photo on the watch, then save or delete it
- **Flash, flip, bezel zoom** — the flash button lights up when flash is on
- **Gallery** — hold the camera button

### Video
- **Record** — start and stop from the shutter, with a live rec timer
- **Follows the phone** — switch modes or start recording on the phone, and the watch keeps up
- **Video snap** — the preview slot becomes a mini shutter for stills while recording
- **Pause** — the burst slot pauses and resumes while recording, and the rec timer waits

### Watch
- **Round layout** — pastel buttons around a big shutter, made for round screens
- **Hold to see names** — hold any button to see what it is
- **Wear Tile** — snap, camera, video, flash, flip and a 3s timer from your watch face

### Phone
- **Settings** — burst count, haptics, countdown beep and pinch sensitivity, synced to the watch
- **Updates** — check for and install new versions from GitHub releases
- **Debug logs** — not working? Export Debug Logs and post both files (logs + labels) in the [Discord](https://discord.gg/gK6wQywwzb), saying which button, what you expected and what happened

---

## Setup

### Download
1. Download the phone and watch APKs from the [releases page](https://github.com/WitherredAway/CameraRemote/releases) (or build the APKs yourself, scroll down for that)

### Install
You'll have to sideload the watch APK using one of these tools:
- [Wear Installer 2](https://play.google.com/store/apps/details?id=org.freepoc.wearinstaller2) ([Website](https://freepoc.org/wear-installer-2-help-page/)) — simple ADB-based installer over Wi-Fi
- [WearLoad](https://play.google.com/store/apps/details?id=com.camope.wearload) ([Website](https://wearload.github.io/index_en.html) · [XDA](https://xdaforums.com/t/app-wear-os-wearload-install-apk-apks-zip-without-debug-mode-and-adb.4766128/)) — install APKs without debug mode or ADB
- [GeminiMan WearOS Manager](https://play.google.com/store/apps/details?id=com.geminiman.wearosmanager) — full-featured watch manager with app installer
- Or use `adb` directly from a computer

If Google Play prevents you from installing the phone APK, please use [Install With Options](https://github.com/zacharee/InstallWithOptions) to install it.

1. Install the `mobile` APK on your Android phone
2. Install the `wear` APK on your Wear OS watch
3. Open the phone app → tap **"Open Accessibility Settings"** → find **CameraRemote** → **Enable** it
4. On your watch: Open CameraRemote → should show **"Connected"**

### Usage
1. Once the accessibility service is enabled, the phone app runs in the background
2. Tap **Open Camera** on the watch to launch your phone's camera
3. Use the watch buttons to control the camera — snap photos, record video, toggle flash, etc.
4. Rotate the bezel to zoom in/out
5. Turn on preview to see each photo on the watch

---

## Details

### How It Works

1. **Watch sends command** — user taps a button, watch sends command via `MessageClient` (Wearable Data Layer API)
2. **Phone receives command** — `WearMessageListenerService` routes the command to `CameraControlService`
3. **Camera app launched** — if not already open, the camera app is launched via standard Android intents
4. **Accessibility controls camera** — `CameraControlService` (an `AccessibilityService`) finds UI elements by content description and performs click actions
5. **Status sent back** — phone sends real-time status updates back to the watch
6. **Preview captured** — after a photo, the phone reads the latest image from MediaStore, resizes it, and sends it to the watch via DataClient

---

### Notes

- Both devices must be connected via Bluetooth for real-time control
- The phone and watch apps share the same application ID (`com.cameraremote.mobile`) for Wearable API pairing
- The AccessibilityService does **not** read or store any personal data — it only interacts with camera app buttons
- No camera, audio, or storage permissions are needed by the phone app itself (your camera app handles those)
- Zoom uses a queue-based approach with 200ms spacing between commands for smooth operation
- Settings are cached on the watch for offline access and synced when connected

---

### Architecture

This is a multi-module Android project:

#### `mobile/` — Phone Companion App
- **`CameraControlService`** — AccessibilityService that finds and clicks camera UI elements (shutter, flash, switch, record) by content description
- **`WearMessageListenerService`** — receives commands from the watch via Wearable Data Layer and routes them to the accessibility service
- **`MainActivity`** — dashboard showing connection status, accessibility service state, settings, and links
- **`SettingsActivity`** — configurable settings (burst count, haptics, countdown beep, pinch sensitivity) synced to watch via DataClient
- **`SettingsManager`** — manages settings with SharedPreferences and Wearable DataClient sync
- **`DeletePhotoActivity`** — handles photo deletion with Android 11+ `MediaStore.createDeleteRequest()` confirmation

#### `wear/` — WearOS Watch App
- **`RemoteActivity`** — main UI with circular button layout, bezel zoom, status display, and preview overlay
- **`CameraRemoteTileService`** — Wear Tile with 6 quick-access camera controls
- **`TileActionActivity`** — transparent activity that receives tile button clicks and sends commands to phone

---

### Building

#### Prerequisites
- Android Studio (Arctic Fox or later)
- Android SDK 34
- Wear OS emulator or physical watch

#### Build
1. Open the project in Android Studio
2. Sync Gradle
3. Build both `mobile` and `wear` modules

```bash
# Build both modules
./gradlew assembleDebug

# Install on phone
./gradlew :mobile:installDebug

# Install on watch
./gradlew :wear:installDebug
```

---

### Requirements

- **Phone**: Android 8.0+ (API 26+)
- **Watch**: WearOS 3.0+ (API 30+)
- Both devices must be paired via the Wear OS app

### Permissions

#### Phone App
- **AccessibilityService** — required to control the camera app UI (find and click buttons)
- **POST_NOTIFICATIONS** — for service status notifications
- **READ_EXTERNAL_STORAGE / READ_MEDIA_IMAGES** — for photo preview feature
- No camera permissions needed — your default camera app handles those

#### Watch App
- **VIBRATE** — for haptic feedback
- No other special permissions (uses Wearable Data Layer only)
