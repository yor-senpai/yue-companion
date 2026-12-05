<div align="center">

![Yue Jarvis AI Hero Banner](docs/images/yue-hero-banner.png)

<p>
  <strong>What is Yue?</strong> A sleek, voice-first <strong>Jarvis AI Phone Agent</strong> built natively for Android.<br/>
  No bloated WebViews. Controls phone apps, alarms, web searches, notes &amp; personal memory in real time via <strong>Gemini Live</strong> &gt;_&lt; !!
</p>

<p>
  <a href="https://github.com/yor-senpai/yue-companion/releases/latest">
    <img src="https://img.shields.io/github/v/release/yor-senpai/yue-companion?style=for-the-badge&color=EC4899&labelColor=14121D&logo=android&logoColor=white" alt="Latest Release" />
  </a>
  <a href="https://github.com/yor-senpai/yue-companion/releases">
    <img src="https://img.shields.io/github/downloads/yor-senpai/yue-companion/total?style=for-the-badge&color=A855F7&labelColor=14121D" alt="Downloads" />
  </a>
  <a href="https://github.com/yor-senpai/yue-companion/stargazers">
    <img src="https://img.shields.io/github/stars/yor-senpai/yue-companion?style=for-the-badge&color=22D3EE&labelColor=14121D" alt="Stars" />
  </a>
  <a href="https://github.com/yor-senpai/yue-companion/network/members">
    <img src="https://img.shields.io/github/forks/yor-senpai/yue-companion?style=for-the-badge&color=10B981&labelColor=14121D" alt="Forks" />
  </a>
</p>

<p>
  <img src="https://img.shields.io/badge/Android-7.0%2B-10B981?style=for-the-badge&logo=android&logoColor=white&labelColor=14121D" alt="Android 7.0+" />
  <img src="https://img.shields.io/badge/Kotlin-2.1-A855F7?style=for-the-badge&logo=kotlin&logoColor=white&labelColor=14121D" alt="Kotlin" />
  <img src="https://img.shields.io/badge/Gemini_Live-Native_Audio-EC4899?style=for-the-badge&logo=googlegemini&logoColor=white&labelColor=14121D" alt="Gemini Live" />
  <img src="https://img.shields.io/badge/Firebase-Auth_%26_Firestore-F59E0B?style=for-the-badge&logo=firebase&logoColor=white&labelColor=14121D" alt="Firebase" />
</p>

<h3>
  <a href="https://github.com/yor-senpai/yue-companion/releases/latest">Download Latest APK</a> •
  <a href="#some-preview">Previews</a> •
  <a href="#-jarvis-phone-agent-tools">Agent Tools</a> •
  <a href="#-setup">Setup</a>
</h3>

</div>

---

## Some Preview

![Quick Look — Jarvis Core](docs/images/preview-jarvis-core.png)

![Quick Look — Phone Agent Modules](docs/images/preview-agent-modules.png)

![Quick Look — Brain Memory & Firebase Sync](docs/images/preview-brain-firebase.png)

---

## ⚡ Jarvis Phone Agent Tools

Yue isn't just a chatbot — she acts directly on your Android device using native **Gemini Live Function Calling**:

| Module | Capability | Voice / Command Example |
| :--- | :--- | :--- |
| **App Launcher** | Fuzzy-matches & opens installed Android apps + aliases (`yt`, `wa`, `spot`) | *"Hey Yue, open YouTube"* / *"Launch Spotify"* |
| **Web & URLs** | Opens live Google Searches & URLs directly on your phone | *"Search latest Android Kotlin news"* |
| **Clock & Timers** | Creates real Android alarms & countdown timers via `AlarmClock` | *"Set an alarm for 7:30 AM called Standup"* |
| **Communications** | Opens Dialer, SMS, Email, WhatsApp & Share sheets prefilled | *"Draft a WhatsApp to say I'm running 10 mins late"* |
| **Folder Agent** | Reads & writes `.md` notes/tasks in your chosen phone folder (`SAF`) | *"Save my project tasks to sprint.md"* |
| **Device Telemetry** | Reads live battery %, charging state, network type & date/time | *"What's my phone battery and sync status?"* |
| **Brain Memory** | Remembers your name, work style, and facts across Cloud & Markdown | *"My name is Rohit, I build AI Android apps"* |

---

## 🧠 5 Specialized Jarvis Modes

- **Assistant Agent**: Routes tasks cleanly across phone control, search, memory, and notes.
- **Phone Control**: Fast app launching, device telemetry, calls, SMS, and WhatsApp intents.
- **Research Agent**: Web search workflows + saving structured notes to your folder.
- **Productivity**: Clock alarms/timers, Markdown tasks, and workflow recall.
- **Copywriter**: Drafts messages/emails and copies outputs directly to clipboard.

---

## 🔥 Setup

1. **Install the APK** from [Releases](https://github.com/yor-senpai/yue-companion/releases/latest).
2. Open **Settings** (`⚙️`) and enter your **Gemini API Key** (`AIza...`).
3. **Optional — Enable Cloud Brain & Google Sign-In**:
   - Tap **Link `google-services.json`** in Settings (or supply `FIREBASE_GOOGLE_SERVICES_B64` in GitHub Secrets when building).
   - Sign in with **Google** or **Email/Password**.
4. **Optional — AntiGem-style Local Folder Brain**:
   - Tap **Select Memory Folder** in Settings to store human-readable `yue_memory.md`, `yue_conversations.md`, and custom `.md` notes right inside your phone storage.
5. Tap the neon-pink **Mic** button and talk naturally with **Yue**!

---

## 🛠️ Build From Source

```bash
git clone https://github.com/yor-senpai/yue-companion.git
cd yue-companion
gradle assembleRelease
```

---

<div align="center">
  <sub>Built with Kotlin, Material 3, Gemini Live WebSockets, Native Canvas &amp; Firebase.</sub>
</div>
