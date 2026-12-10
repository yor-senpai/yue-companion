<div align="center">

![Yue 2.2 Hero Banner](docs/images/yue-hero-banner.jpg)

<h1>Yue 2.2 — Voice-First Android AI Companion</h1>

<p>
  <strong>Yue</strong> is a sleek, voice-first Android AI phone agent &amp; 3D VRM companion powered by <strong>Gemini Live</strong>, an <strong>offline ~37MB "Hey Yue" wake-word AI</strong>, a <strong>Rox-style verified command engine</strong>, and a <strong>zero-dependency Python companion</strong>.
</p>

<p>
  <a href="https://github.com/yor-senpai/yue-companion/releases/latest">
    <img src="https://img.shields.io/github/v/release/yor-senpai/yue-companion?style=for-the-badge&color=A855F7&labelColor=080611&logo=android&logoColor=white" alt="Latest Release" />
  </a>
  <a href="https://github.com/yor-senpai/yue-companion/actions/workflows/build-apk.yml">
    <img src="https://img.shields.io/github/actions/workflow/status/yor-senpai/yue-companion/build-apk.yml?style=for-the-badge&color=8B5CF6&labelColor=080611&label=APK_CI" alt="CI Build" />
  </a>
  <a href="https://github.com/yor-senpai/yue-companion/releases">
    <img src="https://img.shields.io/github/downloads/yor-senpai/yue-companion/total?style=for-the-badge&color=C4A5FF&labelColor=080611" alt="Downloads" />
  </a>
  <a href="https://github.com/yor-senpai/yue-companion/stargazers">
    <img src="https://img.shields.io/github/stars/yor-senpai/yue-companion?style=for-the-badge&color=22D3EE&labelColor=080611" alt="Stars" />
  </a>
</p>

<p>
  <img src="https://img.shields.io/badge/Android-7.0%2B-10B981?style=for-the-badge&logo=android&logoColor=white&labelColor=080611" alt="Android 7.0+" />
  <img src="https://img.shields.io/badge/Kotlin-2.1-A855F7?style=for-the-badge&logo=kotlin&logoColor=white&labelColor=080611" alt="Kotlin" />
  <img src="https://img.shields.io/badge/Python-3.11%2B-3776AB?style=for-the-badge&logo=python&logoColor=white&labelColor=080611" alt="Python" />
  <img src="https://img.shields.io/badge/Gemini_Live-Native_Audio-EC4899?style=for-the-badge&logo=googlegemini&logoColor=white&labelColor=080611" alt="Gemini Live" />
  <img src="https://img.shields.io/badge/Wake_AI-Offline_Vosk_37MB-8B5CF6?style=for-the-badge" alt="Offline Wake Word" />
</p>

<h3>
  <a href="https://github.com/yor-senpai/yue-companion/releases/latest">Download Latest APK</a> •
  <a href="#-visual-previews">Previews</a> •
  <a href="#-rox-style-verified-command-engine">Command Engine</a> •
  <a href="#-python-companion">Python Companion</a> •
  <a href="#-setup">Setup</a>
</h3>

</div>

---

## ✨ Visual Previews

![Dual Live Stage — Orb & 3D VRM](docs/images/preview-jarvis-core.jpg)

![Verified Phone Agent & Command Pipeline](docs/images/preview-agent-modules.jpg)

![Persistent Brain & Python Companion](docs/images/preview-brain-firebase.jpg)

---

## 🎙️ Always-Ready Offline "Hey Yue" Wake Word (~37MB AI)

Even when Yue is minimized or closed in the background, `YueAgentForegroundService` runs an offline **Vosk (`vosk-model-small-en-in-0.4`)** wake-word detector bundled directly in the release APK:

- Say **"Hey Yue"** or **"Yue"** anytime — no internet needed for wake detection.
- Yue immediately frees the wake mic, replies **"Ji, kya hua \<Your Name\>?"**, and seamlessly activates hands-free Gemini Live listening.
- Smart mic handoff prevents `AudioRecord` contention between the wake detector and live voice streaming.

---

## ⚡ Rox-Style Verified Command Engine

Yue 2.2 replaces ad-hoc tool calls with a structured modular command pipeline (`ToolRegistry` → `CommandEngine` → `ScreenContextProvider` → `ExecutionVerifier` → `CommandHistoryStore`):

| Component | Capability | Multi-Turn Example |
| :--- | :--- | :--- |
| **YouTube & Music Control** | Targets YouTube, Spotify, or YT Music; taps exact search results via Accessibility and verifies playback via `MediaSession` | *"YouTube kholo aur Criminal song lagao"* → *"Ye accha nahi lag raha, dusra lagao"* |
| **Failure Recovery Context** | Tracks last attempted commands & active app state across turns | *"Abhi nahi khula"* → Yue checks foreground package & retries automatically instead of asking *"Kya nahi khula?"* |
| **Screen Control & OCR** | Reconciled Accessibility inspection (`read_screen`, `tap_element`, `search_screen`, `type_text`, `scroll_screen`) + continuous Android 14+ `MediaProjection` | *"Screen pe kya hai padho aur Search pe tap karo"* |
| **Gmail & Notifications** | Reads unread Gmail via OAuth, observes WhatsApp/Telegram/SMS alerts, triggers webhooks | *"Check my unread emails and summarize them"* |
| **Safety Guard** | Requires explicit confirmation (`NEEDS_CONFIRMATION`) before sending emails, purchases, or deletes | Confirmation dialog before `send_email` or sensitive taps |

---

## 🧠 Persistent Relationship & Conversation Memory

- **Automatic Life & Relationship Capture**: Remembers names, relationships (partner/girlfriend, friends, family), feelings, preferences, and ongoing stories across both voice and text sessions.
- **Cross-Restart Context**: Persists recent conversation turns and command history locally (`yue_memory.md` / SAF folder) with optional **Firebase Auth + Cloud Firestore/Storage** sync.
- **Feminine Roman-Hinglish & English Persona**: Consistent feminine grammar in Roman-script Hinglish and natural English via Gemini Live (`Aoede`) and Gemini 2.5 Flash Text tool execution.

---

## 🐍 Python Companion (`python/`)

Yue 2.2 ships a zero-dependency Python 3.11+ companion & command planner under [`python/`](python/yue_companion.py):

```bash
# Run interactive Python CLI companion (supports Gemini API + local memory & command planning)
export GEMINI_API_KEY="AIza..."
python3 python/yue_companion.py

# Or launch the local HTTP companion server for Yue Android's External Backend setting
python3 python/yue_companion.py --serve --port 8765

# Run Python unit tests
python3 -m unittest discover -s python/tests -v
```

---

## 🔥 Setup

1. **Install the APK** from [Releases](https://github.com/yor-senpai/yue-companion/releases/latest) (`yue-5.2.0.apk`, includes the bundled ~37MB offline wake-word model).
2. Open **Profile & Memory** (`⚙️` → Voice Settings) and enter your **Gemini API Key** (`AIza...`) and your **First Name** (used when Yue responds *"Ji, kya hua \<Name\>?"*).
3. **Settings (`⚙️`)**:
   - Enable **Hey Yue Wake Word** for always-ready background activation.
   - Enable **Screen Control (Accessibility)** and **Notification Access** for YouTube/Spotify result tapping & real playback verification.
   - Toggle **Screen Reading** whenever you want Android 14+ continuous screen vision (with explicit **Stop Share** control).
4. **Optional Cloud & Folder Brain**: Link `google-services.json` for Firebase sync or pick a local SAF folder for Markdown notes (`yue_memory.md`, `yue_conversations.md`).

---

## 🛠️ Build From Source

```bash
git clone https://github.com/yor-senpai/yue-companion.git
cd yue-companion
cd web-builder && pnpm install && pnpm run build && cd ..
python3 -m unittest discover -s python/tests -v
gradle testReleaseUnitTest assembleRelease
```

---

<div align="center">
  <sub>Yue 2.2 (v5.2.0) · Built with Kotlin, Material 3, Three.js VRM/GLSL, Vosk Offline Wake AI, Gemini Live &amp; Python.</sub>
</div>
