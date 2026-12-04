# Yue Companion (Yue 2.0 VRM + Gemini Live Android APK)

An Android APK companion app (**Yue**) built on **Three.js `0.179.1` + `@pixiv/three-vrm 3.4.1`** inside an optimized single-WebGL `WebView` and powered by **Gemini Live API** (`BidiGenerateContent` WebSocket bidirectional voice).

## Yue 2.0 Highlights
- **Yue Identity Everywhere**: App name, AI persona (`"Your name is Yue"`), transcript labels (`"Yue:"`), speaking status, and dialogs consistently use **Yue**.
- **VRM Optimization Pipeline**:
  - `VRMUtils.removeUnnecessaryVertices()`, `VRMUtils.combineSkeletons()`, and `VRMUtils.combineMorphs()` (compressing `sample_avatar.vrm`'s `399` morph targets down cleanly).
  - MToon outline culling on low/medium tiers, core-only shadow casters on High tier, `alpha: false` 3D backdrop, device-safe texture downscaling with `ImageBitmap.close()`, and decoupled spring-bone step frequency (preserving natural hair sway, eye blinks, lip-sync, and expressions).
- **Centralized `AdaptiveQualityController` (`AUTOMATIC` default, `HIGH` / `MEDIUM` / `LOW`)**:
  - Targets `30 FPS` (`LOW`), `45 FPS` (`MEDIUM`), and `60 FPS` (`HIGH`) with phase-accumulated frame pacing, rolling-window FPS & `1% low` monitoring, anti-oscillation hysteresis, thermal monitoring (`PowerManager`), and RAM pressure protection.
  - Eliminated WebGL context churn and double-VRM reloads on quality changes.
- **Single Rendering Pipeline**: Uses `renderer.setAnimationLoop()`, pauses automatically when hidden or backgrounded, and disposes unused GPU assets cleanly.
- **Diagnostic Dashboard & 8s Benchmark**: Displays Live/Average/`1% low` FPS, frame & work time, pixel ratio, draw calls, triangles, RAM consumption, GPU info, thermal status, crash/context-loss logs, and live benchmark comparisons.
- **Real-Time Gemini Live Audio**: Independent `16 kHz` mic / `24 kHz` playback pipeline with backpressure-aware FIFO buffering (`BoundedPcmQueue`) and full blocking `AudioTrack` writes.

## Setup on Phone
1. Download `yue-companion.apk` from [Releases](../../releases).
2. Open **Yue** and paste your **Gemini API Key** from Google AI Studio.
3. Tap **Save & Connect**, grant microphone permission, and tap the **Mic** button to talk to Yue (or type below).
