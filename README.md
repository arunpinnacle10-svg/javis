# J.A.R.V.I.S — Android Always-Awake AI Assistant (Expo / React Native)

Personal AI mobile assistant APK built with Expo + Kotlin native Android module (`modules/jarvis-core`):
- **Always-Awake Offline Wake Word** (`"Hey Jarvis"`, `"Okay Jarvis"`, `"Jarvis"`) via Sherpa-ONNX Zipformer
- **100% Offline STT + Voice Biometrics** via Moonshine Tiny EN int8 & WeSpeaker CAM++ speaker verification (supports multi-user enrollment)
- **RAM-Aware Offline LLM + Free Cloud Fallback** via bundled `Qwen2.5-0.5B` (4 GB RAM safe) + optional `Qwen2.5-1.5B` in-app download + Google Gemini / Groq Free keys
- **A-to-Z Phone Control, Diagnostics & Live News** (flashlight, Accessibility automation, notifications read/reply, speed test, Auto-Fix, RSS + TTS)

## Clone & Build on Any Machine

1. **Install dependencies & automatically download offline models**
   ```bash
   git clone https://github.com/arunpinnacle10-svg/javis.git
   cd javis
   npm install
   ```
   `npm install` runs `postinstall` (`npm run setup-models` / [setup-jarvis-assets.mjs](scripts/setup-jarvis-assets.mjs)), which automatically downloads and configures all `.gguf`, `.onnx`, `.jar`, and `arm64-v8a` `.so` assets omitted from Git (~650 MB total).

2. **Generate native Android project & build APK**
   ```bash
   npx expo prebuild --platform android --no-install
   cd android
   ./gradlew assembleRelease
   ```
   Output APK: `android/app/build/outputs/apk/release/app-release.apk`
