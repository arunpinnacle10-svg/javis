# J.A.R.V.I.S — Always-Awake AI Android Assistant

An Iron Man J.A.R.V.I.S.-inspired personal AI assistant for Android (`com.jarvis.mobileassistant`) built with **Expo (React Native)** and a custom Kotlin native module (`modules/jarvis-core`). Works **100% offline** with bundled neural models or **Hybrid** with free **Google Gemini** / **Groq** API keys.

---

## Key Capabilities

- **Always-Awake Offline Wake Word:** Continuously listens for `"Hey Jarvis"`, `"Okay Jarvis"`, and `"Jarvis"` via a Foreground Microphone Service (`Sherpa-ONNX` Zipformer KWS), including boot auto-start (`JarvisBootReceiver`) and Digital Assistant role support (`JarvisAssistActivity`).
- **100% Offline Speech-to-Text + Humanoid TTS (English + தமிழ்):**
  - Dual offline ASR engines: `Sherpa-ONNX` Dolphin Base CTC Multi-Lang `int8` (handles **both Tamil & English** offline) and Moonshine Tiny EN `int8` (fast English-only mode), automatically swapping in RAM cleanly.
  - Far-field voice cleanup can switch between Sherpa-ONNX GTCRN and RNNoise for on-device A/B comparison; only one denoiser runs per utterance. RNNoise is pinned to Xiph commit `70f1d256` under its BSD-3-Clause license, and its model download is SHA-256 verified.
  - **Selectable capture flow** in Settings: keep the existing 16 kHz `AudioRecord` path, use Google Oboe 48 kHz duplex with SpeexDSP resampling and WebRTC AEC3/noise suppression, or layer Android AEC/noise suppression before WebRTC AEC3. The Oboe modes route Jarvis replies and wake tones through Oboe so AEC3 receives their playback reference; `MediaPlayer` music and other-app audio are not in that reference. Oboe uses Android's default audio routing; legacy mic-source and Bluetooth overrides do not apply.
  - The Oboe/AEC3 flows are experimental and have not been acoustically benchmarked on physical phones. Their estimated 40 ms AEC delay and speech quality/performance need device testing, especially at far-field distances. Third-party notices are kept in `modules/jarvis-core/android/src/main/cpp/aec3/THIRD_PARTY.md` and `modules/jarvis-core/android/src/main/cpp/speexdsp/COPYING`.
  - Dynamic bilingual TTS automatically switches between Android Tamil (`ta-IN`) and English voices + supports Tamil/Tanglish/English commands & Tamil RSS news.
- **Voice Biometrics (Multi-User Speaker Verification):** Embedded `WeSpeaker CAM++` speaker verification (`speaker_model.onnx`). Enroll one or multiple authorized people (up to 5 voice samples per speaker) and block unrecognized speakers from executing commands.
- **RAM-Aware Offline LLM + Free Cloud Hybrid Mode:**
  - Bundles `Qwen2.5-0.5B-Instruct Q4_K_M` (`468.64 MB`) for offline responses on low-cost **3 GB RAM** phones and above (low-RAM profile: `n_ctx: 1024`, 2 LLM threads, up to 72 generated tokens, 90s idle memory unload).
  - Supports in-app download of `Qwen2.5-1.5B-Instruct Q4_K_M` (`~1.07 GB`) in **Settings** and automatically selects `0.5B` vs `1.5B` based on phone RAM (`ActivityManager.MemoryInfo`).
  - Optional in-app configuration for free **Google Gemini** (`gemini-2.5-flash`) or **Groq** (`llama-3.3-70b-versatile`) API keys.
- **A-to-Z Mobile Control, Music, Diagnostics & Live News:**
  - Flashlight (`on`, `off`, `toggle`, `SOS`, `blink`), volume, screen brightness, Do Not Disturb (DND), alarms/timers, calls/SMS shortcuts, app launcher, and Android settings panels.
  - **Hands-Free Music Control (EN / தமிழ் / Tanglish):** Play, pause, stop, change/next/previous song across offline device MP3s (`MediaStore`), Spotify, YouTube Music, or web fallback, with transient audio ducking while listening for wake commands.
  - Screen reading, tap/type/scroll, Back/Home/Recents, and screenshots via `AccessibilityService`.
  - Incoming notification reading + direct replies via `NotificationListenerService`.
  - **System Doctor & Network Speed Test:** Diagnostics score, Wi-Fi/DNS/download Mbps test, and one-tap **Auto-Fix** (`autoResolveIssues`).
  - **Live News Reader:** Fetches free RSS news + DuckDuckGo/Wikipedia summaries and reads them aloud conversationally.

---

## Developer Prerequisites

Because this app uses custom Kotlin native services, Sherpa-ONNX `.so` binaries, and `llama.rn` C++ compilation, **Expo Go is not supported** — you need a native Android build:

- **Node.js** `20+` or `22 LTS` & `npm`
- **System `tar`** with bzip2 support (pre-installed on Windows 10/11, macOS, and Linux)
- **Java JDK 17** (`JAVA_HOME` configured)
- **Android SDK, NDK, and CMake** (`ANDROID_HOME` configured):
  - `minSdkVersion`: `26` (Android 8.0+)
  - `compileSdkVersion`: `37`
  - `targetSdkVersion`: `36`
  - `buildToolsVersion`: `"37.0.0"`
  - Target ABI: `arm64-v8a` (configured in `app.json`)
- **Physical `arm64-v8a` Android phone** with USB Debugging enabled (recommended; `x86_64` emulators are excluded by `buildArchs: ["arm64-v8a"]`).

---

## Step-by-Step Setup for New Developers

### 1. Clone & Install Dependencies (Auto-Downloads Offline AI Models)

```bash
git clone https://github.com/arunpinnacle10-svg/javis.git
cd javis
npm install
```

- `npm install` runs `"postinstall": "node ./scripts/setup-jarvis-assets.mjs"` automatically, downloading and verifying the large model/native binaries excluded from Git (~650 MB total):
  - `assets/models/qwen2.5-0.5b-instruct-q4_k_m.gguf`
  - `modules/jarvis-core/android/src/main/assets/speaker/speaker_model.onnx`
  - `modules/jarvis-core/android/libs/sherpa-onnx-2.0.3.jar` & `jniLibs/arm64-v8a/*.so`
  - `modules/jarvis-core/android/src/main/assets/kws/*.onnx`
  - `modules/jarvis-core/android/src/main/assets/asr/*.onnx`
  - `modules/jarvis-core/android/src/main/assets/asr_multi/*.onnx`
  - RNNoise's optional model source archive (~56 MB download), used to build the arm64 native denoiser
- If a download is interrupted, resume/retry anytime with:
  ```bash
  npm run setup-models
  ```
- To skip downloading during CI lint/typecheck installs:
  ```bash
  JARVIS_SKIP_ASSETS=1 npm install
  ```

### 2. Generate the Native Android Project

```bash
npx expo prebuild --platform android --no-install
```

*(Uses Continuous Native Generation from `app.json`, `plugins/withJarvisAndroid.js`, and `modules/jarvis-core/`. Never edit `android/` directly for permanent changes — modify `app.json` or `plugins/withJarvisAndroid.js` instead.)*

### 3. Run or Build the Android App

- **Option A — Run Directly on a USB-Connected Phone (Development):**
  ```bash
  npx expo run:android
  ```

- **Option B — Build Standalone Sideloadable Release APK:**
  - **Windows PowerShell:**
    ```powershell
    cd android
    .\gradlew.bat assembleRelease
    ```
  - **macOS / Linux:**
    ```bash
    cd android
    ./gradlew assembleRelease
    ```
  - **Output APK:** `android/app/build/outputs/apk/release/app-release.apk`
  - Install via ADB:
    ```bash
    adb install android/app/build/outputs/apk/release/app-release.apk
    ```

- **Option C — Cloud Build with EAS (No Local Android SDK/NDK Needed):**
  ```bash
  npx eas-cli@latest build --platform android
  ```

### 4. Code Quality Checks

Run TypeScript typechecking and ESLint before committing changes:

```bash
npx tsc --noEmit
npx expo lint
```

---

## On-Device Setup After Installing the APK

1. **Permissions & Background Survival (`Control` Tab):**
   - Grant **Microphone** & **Notifications**.
   - Set **Battery Optimization** to **Unrestricted** so Android keeps `"Hey Jarvis"` running in the background.
   - Optionally enable **Display over other apps** (floating HUD banner), **Accessibility Service** (screen reading & touch/scroll automation), **Notification Access** (read & reply to messages), and **Default Digital Assistant**.
2. **AI Models & Free Cloud Keys (`Settings` Tab):**
   - Offline **`Qwen2.5-0.5B`** extracts automatically inside app storage on first run.
   - On **8 GB+ RAM** phones, optionally tap **Download Qwen2.5-1.5B (~1.07 GB)**; **`Auto (By RAM)`** picks `0.5B` or `1.5B` automatically.
   - Optionally paste a free **Google Gemini** (`https://aistudio.google.com/apikey`) or **Groq** (`https://console.groq.com/keys`) key and tap **Save** to enable **Hybrid** mode.
3. **Voice Biometrics (`Settings` Tab):**
   - Enter speaker names (e.g., `Owner`, `Family`), tap **Record**, and speak 2–3 samples per person.
   - Toggle ON **Only Authorized Voices Can Command** and choose **`Balanced (0.52)`** or **`Strict (0.64)`**.

---

## Project Structure

```text
├── app.json                         # Expo app config, Android SDK & ABI settings
├── plugins/withJarvisAndroid.js     # Gradle, asset noCompress, ProGuard & CMake fixes
├── scripts/setup-jarvis-assets.mjs  # Postinstall script to fetch offline models & AARs
├── assets/models/                   # Bundled offline GGUF LLM models (.gitignore'd binaries)
├── modules/jarvis-core/             # Custom Expo Kotlin Android module & TS bridge
│   ├── index.ts                     # TypeScript native bindings & types
│   └── android/src/main/
│       ├── assets/{asr,kws,speaker}/# Voice models & Wake-word keyword tokens
│       ├── cpp/                      # RNNoise, Oboe, WebRTC AEC3 and SpeexDSP native audio
│       └── java/expo/modules/jarviscore/
│           ├── JarvisForegroundService.kt  # Always-awake mic loop & wake session
│           ├── JarvisWakeWordEngine.kt     # Sherpa-ONNX Zipformer wake-word detector
│           ├── JarvisOfflineStt.kt         # Moonshine Tiny EN int8 offline STT
│           ├── JarvisVoiceBiometrics.kt    # WeSpeaker CAM++ multi-user verification
│           ├── JarvisOfflineLlmBridge.kt   # RAM-aware 0.5B/1.5B GGUF coordinator
│           ├── JarvisBrain.kt              # Hybrid cloud + offline router
│           ├── JarvisDiagnostics.kt        # System Doctor, Speed Test & Auto-Fix
│           ├── JarvisDeviceActions.kt      # Hardware, apps, calls, RSS news & web tools
│           ├── JarvisAccessibilityService.kt
│           └── JarvisNotificationService.kt
└── src/
    ├── app/                         # Expo Router screens (HUD, News, Control, Settings)
    ├── components/                  # ArcReactorOrb & tab navigation
    ├── hooks/use-jarvis.ts          # React state + native event bridge
    └── services/offline-llm.ts      # llama.rn context & HeadlessJS task runner
```
