# Yue Companion (UA Android VRM + Gemini Live)

An Android APK companion app (**Yue**, AI persona **UA**) built on Three.js + `@pixiv/three-vrm` and **Gemini Live API** (`BidiGenerateContent` WebSocket bidirectional voice).

## Features
- **UA Identity**: App name is **Yue** while the companion's AI identity is **UA** (English & Hindi consistent, user-editable prompt with one-tap UA identity reset).
- **Real-Time Gemini Live Audio (Zero Truncation)**:
  - Streams 16 kHz PCM mic input (`AudioRecord` with AEC & Noise Suppressor) and plays 24 kHz PCM native Gemini voice (`AudioTrack` blocking full-write loop).
  - Uses a FIFO backpressure-aware bounded PCM queue (`BoundedPcmQueue`) so burst chunks are never silently dropped mid-sentence, plus full audio diagnostics.
- **Custom VRM Management**:
  - Offline-bundled default UA `.vrm` avatar + `viewer.bundle.js` (`three@0.179.1` + `@pixiv/three-vrm@3.4.1`).
  - Import custom `.vrm` files from Android storage with GLB/humanoid validation before swapping, persistent selection across restarts, and one-tap Reset to Default UA Model.
- **Adaptive Manual VRM Quality System (`HIGH`, `MEDIUM` default, `LOW`)**:
  - Fresh installation always defaults to **MEDIUM**.
  - Centralized `QUALITY_PROFILES` controlling resolution scale, FPS cap, lighting, shadows, tone mapping, and runtime texture downscaling.
  - Multi-signal device capability inspection (`ActivityManager.MemoryInfo`, memory class, CPU cores, WebGL max texture size) with memory warning when selecting `HIGH` on constrained devices.

## Setup on Phone
1. Download `yue-companion.apk` from [Releases](../../releases).
2. Open **Yue** and paste your **Gemini API Key** from Google AI Studio.
3. Tap **Save & Connect**, grant microphone permission, and tap the **Mic** button to talk to UA (or type in the message bar).
