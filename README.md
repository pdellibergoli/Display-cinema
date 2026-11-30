# HUD Cinema P2P — Meta Ray-Ban Display

Direct P2P movie and YouTube streaming from your smartphone to **Meta Ray-Ban Display** smart glasses (`600×600` additive right-lens HUD), consisting of:

1. **HUD Web App (`index.html`)** — tailored for the Meta Ray-Ban Display `600×600` display with **Meta Neural Band** / temple touchpad directional navigation, pure-black transparent background, subtitles, and **WebMCP** voice controls.
2. **Android Sender APK (`android-sender/`)** — native Android companion app with a **Foreground Service** (stream with the phone screen off), lockscreen playback controls, zero-copy local HTTP Range media server, one-tap **Share from YouTube**, glasses-only audio routing, `.srt`/`.vtt` subtitles, and **automatic in-app GitHub updates**.

---

## 1. Installing the Web App on Meta Ray-Ban Display

1. Enable **GitHub Pages** on this repository (`main` branch, root folder) to serve the Web App over HTTPS:
   `https://pdellibergoli.github.io/Display-cinema/`
2. Open the **Meta AI** mobile app on your phone:
   - Enable **Developer Mode** (*Settings → App Info → tap the app version 5 times*).
   - Go to *App Settings → App Connections → Web Apps → Add a Web App*.
   - Paste the HTTPS URL of the Web App.
3. Launch **HUD Cinema** from your glasses' App Launcher: it automatically detects the `600×600` viewport and opens directly in HUD Receiver mode.

### On-Glasses Controls (Meta Neural Band / Temple Touchpad)
During fullscreen HUD playback:
- **Confirm (`Enter`)**: Play / Pause (synced with the smartphone)
- **Left / Right (`←` / `→`)**: Seek `-15s` / `+15s`
- **Up (`↑`)**: Cycle Zoom (`Fit` → `125%` → `150%` → `Fill`)
- **Down (`↓`) / Back (`Escape`)**: Open the HUD overlay menu (`Play/Pause`, `Audio`, `Zoom`, `Brightness 100%–35%`, `Subtitles CC`, `Exit`)

### Voice Controls (WebMCP with Meta AI)
While the Web App is active on the glasses, Meta AI can invoke built-in page tools (`connect_pin`, `playback_control`, `seek_video`, `adjust_display`, `play_youtube`), such as:
- *"Connect to PIN 4821"*
- *"Pause the movie"* / *"Resume playback"*
- *"Skip forward 30 seconds"* / *"Go back 15 seconds"*
- *"Set zoom to 125%"* / *"Lower brightness to 55%"* / *"Turn off subtitles"*

---

## 2. Android Sender App (`android-sender/`)

### Key Features
- **Native Screen Mirroring + Internal Audio (`MediaProjection` + `AudioPlaybackCapture`)**: Cast your authenticated official YouTube app, Twitch, browser, or any non-DRM app directly to the Meta Ray-Ban Display (`600px` scaled with automatic portrait/landscape rotation and internal Android 10+ audio capture).
- **Direct YouTube Playback (1-tap Share)**: From the official YouTube Android app, tap **Share → HUD Cinema Sender** (or paste any `youtube.com`, `youtu.be`, `Shorts`, or `Live` link). The video plays directly inside the glasses' `600×600` HUD when allowed by YouTube embed playback, while your phone and lockscreen notification act as a remote control.
- **Automatic In-App Updates from GitHub**: On startup (or via the **Aggiorna** button), the app checks `version.json` on the `latest` GitHub Release, downloads the updated APK with live progress, and launches Android's installer for seamless in-place upgrades (preserving your saved PIN and signing certificate).
- **Screen-Off Background Streaming**: Runs a `mediaPlayback` `ForegroundService` with `PARTIAL_WAKE_LOCK` and `WifiLock` so you can lock your phone and put it in your pocket.
- **Lockscreen & Notification Controls**: `-15s`, `Play/Pause`, `+15s`, and `Stop` directly from the Android notification shade and lockscreen.
- **Zero-Copy Local Media Server**: Built-in loopback HTTP/1.1 Range server (`127.0.0.1`) streaming `MP4`, `MKV`, `WebM`, and `MOV` files directly from Android storage with instant scrubbing.
- **600p Glasses Profile**: Caps outgoing WebRTC resolution and bitrate to keep the glasses' Snapdragon AR1 cool and extend battery life.
- **Glasses-Only Audio**: Routes audio exclusively to the WebRTC stream so your phone speakers stay silent.
- **Subtitles (`.srt` / `.vtt`)**: Rendered in high-contrast typography inside the bottom pure-black band of the `600×600` lens below 16:9 video.
- **OLED Blackout Mode**: Optional pitch-black phone screen overlay for ultra-low power consumption on OLED devices.

### Download or Build the APK
- **Direct Download from GitHub Releases (Recommended)**: Open [Releases → Latest](https://github.com/pdellibergoli/Display-cinema/releases/latest) on your Android smartphone and tap **`HUD-Cinema-Sender.apk`** to download and install. Future updates will be detected and offered automatically inside the app.
- **From GitHub Actions**: You can also download the `HUD-Cinema-Sender-APK` artifact from **Actions → Build & Publish Android Sender APK**.
- **Local Build**:
  ```bash
  cd android-sender
  ./gradlew assembleDebug
  ```
  The compiled APK is output to `android-sender/app/build/outputs/apk/debug/app-debug.apk`.

---

## Shared Protocol (Web App ↔ Android APK)
Both clients communicate via PeerJS (`hud-meta-cinema-<4_DIGIT_PIN>`) using a JSON-serialized WebRTC DataChannel (`serialization: "json"`):

- **Glasses → Smartphone**:
  - `{ type: "cmd", action: "togglePlay" | "play" | "pause" | "seek" | "seekTo" | "requestState" | "requestStream", delta?, time? }`
  - `{ type: "yt_state", videoId, title, currentTime, duration, paused }`
  - `{ type: "yt_error", code, message }`
- **Smartphone → Glasses**:
  - `{ type: "state", title, currentTime, duration, paused, source }`
  - `{ type: "subtitle", text }`
  - `{ type: "info", message }`
  - `{ type: "youtube_load", videoId, startSeconds?, title? }`
  - `{ type: "youtube_cmd", action: "togglePlay" | "play" | "pause" | "seek" | "seekTo" | "stop", delta?, time? }`