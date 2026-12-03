# UA Companion (Riko Android VRM + Gemini Live)

An Android APK port of [Project Riko](https://github.com/rayenfeng/riko_project) rebuilt for mobile using **Gemini Live API** (`BidiGenerateContent` WebSocket bidirectional voice) and an offline **Three.js + `@pixiv/three-vrm`** renderer tuned for **2GB RAM Android devices**.

## Features
- **Gemini Live Bidirectional Voice**: Real-time 16kHz PCM mic streaming and 24kHz PCM native Gemini voice playback (no GPT-SoVITS or Fish Audio server required).
- **Real-time VRM Lip-Sync**: Mouth (`aa` / `ih`) animates from live Gemini audio amplitude, plus natural blinking, idle breathing, and orbit touch controls.
- **2GB RAM Optimized**:
  - Offline-bundled `sample_avatar.vrm` and minified `viewer.bundle.js` (no external CDN fetches).
  - Default Low-RAM WebGL mode (`antialias: false`, `low-power`, 30 FPS cap, pixelRatio ≤ 1.0).
  - Lightweight Android Views + bounded PCM streaming buffers (no Jetpack Compose or local ML model RAM overhead).
- **Custom VRM & Persona**: Import any `.vrm` file from phone storage, customize Riko's system prompt, voice (`Aoede`, `Kore`, `Zephyr`, etc.), or switch between Hands-Free Live Mic and Push-to-Talk.

## Setup on Phone
1. Install the `.apk` from [Releases](../../releases).
2. Open **UA Companion** and paste your **Gemini API Key** from Google AI Studio.
3. Tap **Save & Connect**, grant microphone permission, and tap the **Mic** button to talk to Riko (or type in the chat bar).
