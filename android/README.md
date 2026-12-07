# Baba TTS Android - Persistent Floating Overlay HUD

A native Android streaming companion app for **Baba TTS**, providing an always-on-top, non-intrusive floating HUD designed for mobile gaming and live broadcasting with **Streamlabs Mobile** and **Prism Live**.

---

## 🌟 Key Features

1. **Persistent Top-Right Floating Overlay (`SYSTEM_ALERT_WINDOW`):**
   - Managed via a dedicated `FloatingOverlayService` using `WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY`.
   - Starts near the top-right corner with `LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS` so landscape games never clip the HUD.
   - **Zero Game Interruption (`FLAG_NOT_FOCUSABLE` | `FLAG_NOT_TOUCH_MODAL`):** Does not steal keyboard focus, touch inputs, or virtual joystick controls in mobile games (PUBG Mobile, COD Mobile, Free Fire).
   - **Stealth Dock Mode:** When idle, auto-collapses to a compact docked badge so it never blocks the minimap or field of view.
   - **Active Speaking Mode:** Expands while speaking to show equalizer bars, the sender's name and the message (up to 8 lines; longer messages end in "…"), with the current word highlighted.
   - **Move & Skip:** Long-press to drag; the position is remembered. Swipe sideways to skip the current message.

2. **Streamlabs Mobile Audio Integration (`AudioPlaybackCapture`):**
   - Configured with `AudioAttributes.ALLOW_CAPTURE_BY_ALL`, `AudioAttributes.USAGE_MEDIA`, and `AudioAttributes.CONTENT_TYPE_SPEECH`.
   - Android 10+ internal screen audio capture in Streamlabs and Prism Live records the TTS voice directly into the live broadcast stream alongside mobile game audio.

3. **In-HUD Moderation & Quick Actions:**
   - ⏭️ **Skip:** Immediately halts current speech and advances the FIFO queue.
   - 🚫 **Ban:** Blacklists sender and purges all their messages from the queue.
   - 🔇 **Mute:** Instantly mutes audio output without stopping chat ingestion.

4. **Standalone Interactive Demo & Simulator:**
   - One-tap permission grant wizard.
   - Preset simulation triggers: Greeting, Long message, 3 in a row, and a typed message.

5. **Light & dark theme:**
   - The gear at the top opens Settings: System (default), Light or Dark, plus licences and the app version. The floating overlay is always dark glass.

6. **In-app updates (never automatic):**
   - Settings → **Check for updates** asks GitHub for a newer `android-v*` release. Nothing is checked, downloaded or installed until the user taps it, and then **Update now**.
   - The APK must come from this repo's release downloads and match the release's `SHA256SUMS.txt`. Before Android sees it, the app checks it is the same package, a higher `versionCode`, and signed with the same key as the installed copy; Android then shows its own install screen.
   - The first update asks the user to allow **Install unknown apps** for Baba TTS. Updates are blocked while recording or live. The app closes while Android installs the update.

---

## 🏗️ Architecture

```
android/
├── app/
│   ├── src/main/
│   │   ├── AndroidManifest.xml          # Overlay & Foreground Service permissions
│   │   ├── java/com/babatts/overlay/
│   │   │   ├── capture/                 # Screen recording + YouTube Live (RootEncoder)
│   │   │   │   ├── ScreenCaptureService.kt  # Foreground capture service, encoder, reconnect
│   │   │   │   ├── CameraPipFilterRender.kt # In-place scissored GL camera PiP filter
│   │   │   │   ├── PipCameraSession.kt      # Lightweight Camera2 session (front or back lens)
│   │   │   │   ├── DuckingAudioSource.kt    # Game/TTS/mic capture, ducking, TTS check
│   │   │   │   ├── TtsCaptureMonitor.kt     # Warns when viewers can't hear TTS
│   │   │   │   ├── StreamKeyStore.kt        # Keystore-encrypted stream key
│   │   │   │   └── youtube/                 # Sign-in + broadcast creation (Data API v3)
│   │   │   ├── model/ChatMessage.kt     # Chat data model
│   │   │   ├── service/FloatingOverlayService.kt # WindowManager overlay service
│   │   │   ├── tts/BabaSpeechEngine.kt  # Speech queue: Azure + system TTS, word timing
│   │   │   ├── tts/AzureTtsClient.kt    # Azure WebSocket/REST synthesis with backoff
│   │   │   ├── youtube/                 # Live chat poller and message parser
│   │   │   └── ui/
│   │   │       ├── MainActivity.kt          # Controller dashboard
│   │   │       └── preview/                 # Stream composition preview, TextureView camera & math
│   │   └── res/
│   │       ├── layout/overlay_bubble.xml # Floating HUD layout (Bubble + Username + Message + Actions)
│   │       ├── layout/activity_main.xml  # Interactive controller dashboard
│   │       └── drawable/                # Glassmorphic shapes and Baba mascot
│   └── src/test/java/com/babatts/overlay/
│       ├── AudioAndQueueTest.kt         # TTS engine, queue & overlay unit tests
│       └── *Test.kt                     # Capture config, ducking, monitor, stream key, YouTube API
├── build.gradle.kts                     # Root build configuration
├── settings.gradle.kts                  # Project settings
└── local.properties                     # Android SDK path configuration
```

---

## 🚀 Building & Running

### Prerequisites
- Android SDK (API 26+)
- Android NDK 28.2.13676358 and CMake 4.1.2 (SDK Manager; builds the bundled RNNoise)
- JDK 17+
- Gradle 9.3+ (included via Gradle Wrapper)

### Run Unit Tests
```bash
./gradlew test
```

### Build Debug APK
```bash
./gradlew assembleDebug
```
Output APK location:
`android/app/build/outputs/apk/debug/app-debug.apk`

### Release signing
Release builds (`./gradlew assembleRelease`) are minified and signed with the release key in `android/keys/` (or the properties file named by `BABA_TTS_KEYSTORE_PROPERTIES`). `android/keys/keystore.properties`:
```properties
storeFile=baba-tts-release.jks
storePassword=...
keyAlias=baba-tts
keyPassword=...
```
- `android/keys/` is git-ignored: the keystore and its passwords must **never be committed or pushed**. Back them up somewhere else too (password manager, USB drive): without them no update can ever be installed over an existing copy.
- Without that file, release builds come out unsigned.
- YouTube sign-in uses one Android OAuth client (with custom URI scheme enabled) for debug and release builds (see below); release keys need no extra OAuth client registration.
- Releases from v0.0.6-beta on are signed with this key; earlier betas were debug-signed, so they must be uninstalled once.

### Publishing a release
Attach the APK as `baba-tts-android-vX.Y.Z-beta.apk` plus a `SHA256SUMS.txt` (`sha256sum` format) to a GitHub prerelease tagged `android-vX.Y.Z-beta`. The in-app updater refuses releases without both.

### Install on Device
```bash
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

---

## 🎥 Record & Go Live

Pick **Record** or **Go Live** at the top of the Go Live tab. The button, status and timer always say which one is running (*Recording*, *Going live…*, *Live on YouTube*). In Go Live, **Also save a copy on phone** records the stream at the same time.

### Going live on YouTube
- **New broadcast:** set the title, privacy and **Category** (default **Science & Technology**).
- **Existing broadcast:** choose an upcoming or already live broadcast of your channel. Its title, privacy and category stay as they are on YouTube, and the app streams to the broadcast's own stream key.
- The app says **Live on YouTube** only after YouTube confirms it. *Going live…* means YouTube is still waiting for the video.
- Ending a stream in an existing broadcast asks whether to end the broadcast on YouTube or only stop sending from this phone. The app never deletes an existing broadcast.
- **Use a stream key instead** streams without signing in.
- **Read live chat aloud** needs no channel ID when you are signed in. **Chat options** can still point it at another channel.

### Capture
The app captures the Android display alongside internal audio (games + Baba TTS speech) and an optional microphone track, supporting local MP4 recording (`Movies/BabaTTS/BabaTTS_yyyyMMdd_HHmmss.mp4`), YouTube Live RTMPS streaming, or both simultaneously. Audio is 48 kHz stereo 128 kbps AAC.

### Options
- **Orientation:** **Vertical (9:16)** (`720×1280` / `1080×1920`, default) or **Horizontal (16:9)** (`1280×720` / `1920×1080`).
- **Quality:** **720p** (3 Mbps default, 30 fps) or **1080p** (5 Mbps default, 30 fps). If the phone's encoder can't do 1080p, the app steps down to 720p and says so.
- **Video bitrate:** **Auto** (starts at 3 Mbps for 720p / 5 Mbps for 1080p and adapts to network congestion while streaming) or fixed presets (**2M**, **3M**, **5M**, **8M**). Note that when saving a copy while live, *Auto* congestion scaling also applies to the local MP4 file.
- **Frame:** *Fit* adds black bars; *Fill* crops the edges to fill the frame.
- **Camera:** toggles a rounded small camera corner over the recorded/streamed frame (composited inside the OpenGL encode pipeline so your phone screen stays unobstructed and Fill-mode cropping never cuts off corner cameras). **Which camera** picks **Front** or **Back** (shown when the phone has both) and can be switched **live**; the app opens the new lens only after the old one has fully closed, since many phones can't run two cameras at once. Supports corner presets, tap or drag anywhere inside the stage preview, **S / M / L / XL / XXL** sizes, and **Mirror camera** for the front lens (the back camera is never mirrored) — all adjustable **live during an active stream**. If camera permission is denied or the phone has no camera, the stream continues screen-only with a non-fatal warning.
- **Mic volume:** 0–200% with a live level meter. Changes are heard at once, also in the middle of a stream or recording. A hard limiter keeps the mic at or below −3 dBFS.
- **Noise removal:** **Off**, **Standard** (the phone's own) or **Strong** ([RNNoise](https://github.com/xiph/rnnoise), runs on the phone). Can be switched while live.
- **Auto-lower game sound** (set before starting): lowers game and other phone audio to 30% while TTS speaks or you talk into the mic, and comes back after. Mic and TTS always come first: if everything together would overload, only the phone audio is turned down. Use headphones: without them, loud game sound picked up by the mic can also trigger ducking.
- **Viewers always hear TTS:** the app checks the captured audio live. If TTS isn't reaching the recording or stream (a voice app blocking capture, a phone that can't separate the audio), it stops ducking for TTS and shows a warning on the card and in the notification. Only your own overlay Mute silences TTS on purpose.
- **Privacy** for broadcasts created by sign-in defaults to **Public**; change it on the card.
- **Stream key** is encrypted with the Android Keystore and excluded from backups.

### Limitations & Notes
- **Android 10+ (API 29+) Required:** Internal audio capture (`AudioPlaybackCapture`) is unavailable on Android 9 and below; on older versions the card displays *"Requires Android 10+"* with controls disabled.
- **Choose "Entire screen":** When prompted by Android's screen-sharing dialog on Android 14+, keep **"Entire screen"** selected so the Baba TTS floating overlay remains visible in the recording/stream.
- **Game Audio Capture Blocking:** Some games or media apps explicitly opt out of `AudioPlaybackCapture` (`ALLOW_CAPTURE_BY_NONE`), which will silence their audio while Baba TTS remains audible.
- **Bluetooth Headset Mic Quality:** Enabling **Microphone** while using a Bluetooth headset switches the headset to HFP/call profile, lowering playback audio quality.
- **YouTube 24-Hour Verification Wait:** Brand-new YouTube channels must enable Live Streaming in YouTube Studio and wait up to 24 hours before YouTube accepts RTMPS broadcasts for a pasted stream key.

---

## 🔑 YouTube sign-in setup

The **Go Live** tab supports **Sign in with YouTube** (creates and binds a YouTube Live broadcast automatically via the YouTube Data API v3, and reads your own live chat without a channel ID).

- Sign-in opens **Google's sign-in page** in an external browser (Chrome or a browser chosen from the picker when multiple browsers are installed; OAuth 2.0 with PKCE, redirect `com.babatts.overlay:/oauth2redirect`). Google presents both its **Google account picker** and its **YouTube channel / Brand Account picker**, so you can choose any channel under the same Gmail (including Brand Account channels).
- **Switch** opens the YouTube channel switcher bottom sheet to switch to another channel on the same email, switch Google accounts, toggle manual stream-key streaming (without signing out), or sign out (**Sign out**). When using a stream key, live chat continues reading your signed-in channel unless you enter a different `@handle` or Channel ID under **Read live chat aloud**. Signing in to a channel switches back to automatic YouTube broadcast mode; **Sign out** clears your saved login while preserving stream-key mode. The current channel stays active until the new selection succeeds.
- The refresh token is encrypted with an Android Keystore key and excluded from backups; access tokens live in memory only.

> **Note:** If you only want to use the **stream-key** option (pasting a stream key or `rtmps://` URL directly), **none of the setup below is required**.

Because external-browser PKCE web sign-in uses one Android OAuth client across debug and release builds (with no client secret shipped in the APK), you only need one Android OAuth client in your own Google Cloud project:

1. **Create a Google Cloud project** in the [Google Cloud Console](https://console.cloud.google.com/).
2. **Enable the API:** Go to **APIs & Services → Library**, search for **YouTube Data API v3**, and click **Enable**.
3. **Configure the OAuth consent screen:**
   - Go to **APIs & Services → OAuth consent screen** (or **Google Auth Platform → Branding / Audience**).
   - Choose **External** user type and keep publishing status in **Testing** mode *(note: in Testing mode Google expires OAuth refresh tokens after 7 days, prompting a quick re-sign-in; personal builds can move to In production if desired)*.
   - Add the `https://www.googleapis.com/auth/youtube` scope.
   - Add your Google account(s) under **Test users** (Google allows up to **100 test users** in Testing mode; during sign-in Google will display an *"unverified app"* warning that you can continue past).
4. **Get a signing certificate SHA-1** (required when creating the Android client):
   - For local **debug** builds, inspect the Android debug keystore (`androiddebugkey`):
     ```bash
     # macOS / Linux
     keytool -list -v -keystore ~/.android/debug.keystore -alias androiddebugkey -storepass android -keypass android

     # Windows (PowerShell)
     keytool -list -v -keystore "$env:USERPROFILE\.android\debug.keystore" -alias androiddebugkey -storepass android -keypass android
     ```
     (Or run `./gradlew signingReport` inside `android/` and copy the `SHA1` under `Variant: debug`.)
5. **Create the Android OAuth client:**
   - Go to **APIs & Services → Credentials → Create Credentials → OAuth client ID**.
   - Application type: **Android**.
   - Package name: `com.babatts.overlay`.
   - SHA-1 certificate fingerprint: paste the SHA-1 from step 4.
   - Under **Advanced settings**, tick **Enable custom URI scheme** (without it Google rejects `com.babatts.overlay:/oauth2redirect` with `Error 400: invalid_request`; if Google disables custom URI schemes in the future, switch to a Web client with an HTTPS App Link redirect).
   - Save, then set the client ID in `YouTubeOAuth.CLIENT_ID` (`app/src/main/java/com/babatts/overlay/capture/youtube/YouTubeOAuth.kt`). Client IDs are public; there is no client secret. Changes can take a few minutes to propagate.

### Quota Notes
- YouTube Data API v3 has a default quota of **10,000 units/day**.
- Creating a broadcast (`liveBroadcasts.insert` + `liveBroadcasts.bind` + `liveStreams.list`/`insert`) uses only a small fraction of the daily quota (around **100–200 units** per stream start, and Baba TTS reuses one persistent `liveStream` ID across sessions).
