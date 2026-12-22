# CallMind AI (On-Device Embedded Backend)

A standalone Android app where the **entire backend runs inside the Android APK** — no external Node.js server, no PC, no tunnel, and no remote gateway required.

## What's Inside One APK

- **Embedded Call Orchestrator (`CallMindBackend`)**: Direct in-process connection to Android `InCallService` and `TelecomManager`.
- **Embedded SQLite Database (`callmind.db`)**: Stores calls, call events, live/saved transcripts, and AI-taken messages/summaries locally.
- **Embedded Gemini Live Voice Agent (`GeminiLiveCallAgent`)**: Connects directly over WebSocket to Gemini Live (`BidiGenerateContent`) for:
  - **Outgoing AI calls**: Enter a phone number and goal (or tap a preset), tap **AI Call**, and the AI dials, speaks naturally, confirms details, saves a summary (`save_call_summary`), and hangs up (`end_call`).
  - **Incoming AI auto-answer**: Toggle on to have the AI answer incoming calls automatically after a configurable delay, take structured messages (`take_message`), and hang up politely.
  - **One-tap AI Answer / Mid-call handoff**: Incoming screen has **Answer with AI**, **Answer (You)**, and **Decline**. Active calls support **Hand to AI** and **Take over** (returning audio to the handset via `exitBackgroundAudioProcessing`).
  - **No-SIM Test AI mode**: Test your Gemini key, voice, and prompt directly on the phone's mic and speaker before dialing.
- **Embedded Loopback Media WebSocket (`127.0.0.1:47822`)**: Connects the app's shell-UID `CallAudioEngine` (`VOICE_DOWNLINK` + `TYPE_TELEPHONY`) straight to the in-app AI agent.
- **Optional On-Phone REST API & Mini Console (`8787`)**: Loopback by default (LAN toggleable), protected by a generated `cm_...` API key:
  - `GET /health`
  - `GET /` (mini browser console)
  - `GET /v1/status`
  - `GET /v1/calls`, `POST /v1/calls`, `GET /v1/calls/:id`
  - `POST /v1/calls/:id/answer|reject|hangup|hold|unhold|dtmf`
  - `POST /v1/calls/:id/agent`, `DELETE /v1/calls/:id/agent`
  - `GET /v1/calls/:id/transcript`, `GET /v1/calls/:id/events`
  - `GET /v1/messages`, `GET /v1/settings`, `PUT /v1/settings`

## First-Time Phone Setup

1. Install `app-debug.apk` on an Android 10+ phone with a SIM.
2. Complete the 4 setup steps in **Call & AI**:
   - **Default phone app**: Grant the Dialer role so the app handles calls.
   - **Call audio helper**: Connect to Wi-Fi once, tap **Set up**, enable *Wireless debugging* in Developer options, tap *Pair device with pairing code*, and enter the 6-digit code in the notification. (After that, works on mobile data until reboot.)
   - **Gemini Live API key**: Open **Settings**, paste your Gemini API key, choose model/voice, enter your name/notes, and tap **Save Settings**.
   - **Background running**: Exempt from battery optimizations so auto-answer stays reliable.

## Build & Test

Requires JDK 17, Gradle 8.11+, and Android SDK 35 (`build-tools 35.0.0`).

```powershell
$env:JAVA_HOME = "$env:USERPROFILE\.local\jdk-17"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
& "$env:USERPROFILE\.local\gradle-8.11.1\bin\gradle.bat" testDebugUnitTest assembleDebug
```

APK output: `app/build/outputs/apk/debug/app-debug.apk`.
