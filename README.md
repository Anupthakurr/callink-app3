# CallMind AI (`callink-app3`)

**An Android dialer and AI voice calling app with the entire backend embedded inside the APK.**

CallMind AI turns an Android phone's SIM card into an autonomous AI calling assistant—placing goal-driven outbound calls, answering incoming calls with AI, transcribing conversations live, saving structured messages/summaries to on-device SQLite, and exposing an optional local REST API & web console right from the phone. No external server, no PC, no tunnel, and no root required.

---

## Features

- **Make AI Outbound Calls**
  - Dial any phone number with a custom **AI Call Goal** (or one-tap presets like *Book table*, *Order status*, *Reminder*, *Callback*).
  - Once the remote party answers, the embedded Gemini Live agent opens the conversation, handles back-and-forth dialogue with barge-in support, saves a structured outcome (`save_call_summary`), and hangs up politely (`end_call`).
- **Answer Incoming Calls with AI**
  - **Auto-Answer Mode:** Automatically answer incoming SIM calls after a configurable delay (`0–15s`) and act as your personal receptionist using your name and custom notes.
  - **One-Tap AI Answer:** On the incoming call screen, choose **Answer with AI**, **Answer (You)**, or **Decline**.
  - **Mid-Call Handoff & Takeover:** Tap **Hand to AI** during a live manual call to let the AI take over silently, or tap **Take over** to return call audio back to your handset (`exitBackgroundAudioProcessing`).
- **No-SIM AI Test Mode**
  - Run **Test AI on mic & speaker** directly on the phone to verify your Gemini API key, voice, latency, and instructions before dialing a real carrier number.
- **On-Device SQLite History & Transcripts**
  - Stores calls, call state events, live/completed transcripts, and AI-captured messages/summaries locally in `callmind.db`.
  - Filter by **All calls**, **AI calls**, or **Messages**, and open any call for full chat bubbles, urgency level, callback details, and event timeline.
- **Embedded Local REST API & Mini Web Console**
  - Runs an HTTP/1.1 server directly inside the app (default port `8787`, loopback `127.0.0.1` by default, optional LAN `0.0.0.0` toggle) protected by an auto-generated `cm_...` API key.
  - Includes a built-in responsive web dashboard at `GET /` for placing AI calls and inspecting calls/messages from a browser when LAN access is enabled.
- **Adaptive Light & Dark Theme**
  - Clean monochrome Material interface with live state indicators and automatic dark mode (`values-night`).

---

## Architecture

Everything runs inside one Android app process (`com.callmind.ai`) alongside its self-bootstrapped shell-UID audio helper (`callmind_shell`):

```text
  Mobile Network (SIM)
          │
          ├── Call control (Telecom / CallMindInCallService)
          │         └──▶ CallMindBackend (Foreground Service + SQLite + Orchestrator)
          │                   │
          │                   ├──▶ GeminiLiveCallAgent ◀──WSS──▶ Gemini Live API
          │                   │         (24 kHz → 16 kHz PCM, barge-in, tools)
          │                   │
          │                   └──▶ EmbeddedHttpServer
          │                             ├── ws://127.0.0.1:47822/v1/device-media
          │                             └── http://127.0.0.1:8787 (/health, /v1/*, /)
          │                                       ▲
          └── Call audio (VOICE_DOWNLINK / TELEPHONY TX)
                    └──▶ CallAudioEngine (shell UID 2000 via Wireless debugging)
```

### How Call Audio Routing Works
- When a call runs in **AI mode**, `CallMindInCallService` places the call into Android's background audio processing state (`enterBackgroundAudioProcessing()`) so the handset speaker and mic stay silent.
- A shell-UID worker process (`callmind_shell`, started on-device via Wireless debugging without a PC or root) captures `VOICE_DOWNLINK` (caller audio) and injects AI speech into `AudioDeviceInfo.TYPE_TELEPHONY` (call uplink) as 16 kHz mono 16-bit PCM frames over the authenticated loopback WebSocket (`127.0.0.1:47822`).
- For **manual calls**, background audio processing is skipped so the phone works as a normal dialer.

---

## Screens & Controls

1. **Call & AI (Home Tab)**
   - **Setup checklist:** Guides through Default phone app, Call audio helper, Gemini API key, and Battery optimization exemption (collapses into a single status bar once ready).
   - **Place a call:** Phone number input, AI Call Goal box + quick presets, **AI Call**, **Manual Call**, and **Test AI on mic & speaker**.
   - **Auto-answer switch:** Quick toggle for incoming AI call handling.
2. **In-Call Screen (`InCallActivity`)**
   - Shows caller number, call timer, Gemini Live & audio status banner, and scrolling **live transcript bubbles**.
   - Incoming ringing actions: **Answer with AI**, **Answer (You)**, **Decline**.
   - Active call actions: **Hand to AI / Take over**, **Hold / Resume**, **DTMF Keypad**, **End call**.
3. **History Tab & Call Details (`CallDetailActivity`)**
   - Filter between **All calls**, **AI calls**, and **Messages**.
   - View saved AI outcomes/messages (caller name, reason, callback number, urgency), full transcript, and Telecom/AI event log.
4. **Settings Tab**
   - **Gemini Live AI:** API key, model (`gemini-3.8-live`, `gemini-live-1`, `gemini-2.5-flash-native-audio-preview-09-2025`, or custom), voice (`Kore`, `Puck`, `Charon`, `Fenrir`, `Aoede`), max call duration (`1–30` min).
   - **Incoming AI Receptionist:** Auto-answer toggle, answer delay (`0–15s`), your name, notes AI may share with callers, and optional outbound opening line.
   - **Embedded REST API Backend:** Enable/disable server, allow LAN access (`0.0.0.0`), port, API key copy/rotate, and restart call-audio helper.

---

## Requirements & First-Time Setup

### Requirements
- **Android 10+** (`minSdk = 29`, `targetSdk = 35`) with an active SIM card
- **Gemini API key** from Google AI Studio (`aistudio.google.com`)
- **Wi-Fi connection (once per reboot)** for Android's built-in Wireless debugging bootstrap (mobile data works afterwards until reboot)

### Setup Steps on the Phone
1. Install `app-debug.apk`.
2. Open **CallMind AI** and complete the 4 setup items on the **Call & AI** tab:
   - **1. Default phone app:** Tap **Set** and select **CallMind AI**.
   - **2. Call audio helper:** While on Wi-Fi, tap **Set up**, enable **Developer options → Wireless debugging**, tap **Pair device with pairing code**, and enter the 6-digit code in the notification reply.
   - **3. Gemini Live API key:** Open **Settings**, paste your Gemini API key, configure your name/voice/model, and tap **Save Settings**.
   - **4. Background running:** Tap **Allow** to exempt the app from battery sleep so background auto-answer stays active.
3. *(Xiaomi / MIUI / HyperOS devices)*:
   - To install via `adb install`, enable **Developer options → Install via USB** (or transfer and tap the APK via File Manager).
   - In App Info → **Battery saver**, select **No restrictions** (and enable **Autostart** if needed) so background calls aren't throttled.

---

## Embedded REST API Reference

When enabled in **Settings → Embedded REST API backend** (default port `8787`):
- Authenticate `/v1/*` requests using `X-API-Key: <key>`, `Authorization: Bearer <key>`, or `?apiKey=<key>`.
- Copy your `cm_...` key from **Settings**.

| Method & Path | Description |
|---|---|
| `GET /health` | Public health check (`{"ok":true,"service":"callmind-embedded","version":"1.0.0"}`) |
| `GET /` | Built-in browser console UI |
| `GET /v1/status` | Backend, Gemini config, audio helper status, and active call IDs |
| `GET /v1/calls` | List recorded calls (`?limit=50`) |
| `POST /v1/calls` | Place a call: `{"to":"+919876543210","ai":true,"prompt":"...","voice":"Kore"}` |
| `GET /v1/calls/:callId` | Call details, transcript, and saved message |
| `GET /v1/calls/:callId/transcript` | Transcript lines for a call |
| `GET /v1/calls/:callId/events` | Call lifecycle & AI events |
| `POST /v1/calls/:callId/answer` | Answer ringing call (optional `{"ai":true}`) |
| `POST /v1/calls/:callId/reject` | Decline ringing call |
| `POST /v1/calls/:callId/hangup` | End active call |
| `POST /v1/calls/:callId/hold` / `unhold` | Hold or resume call |
| `POST /v1/calls/:callId/dtmf` | Send DTMF tones: `{"digits":"12#"}` |
| `POST /v1/calls/:callId/agent` | Hand active/ringing call to AI (optional `{"prompt":"..."}`) |
| `DELETE /v1/calls/:callId/agent` | Stop AI and return call audio to handset |
| `GET /v1/messages` | List AI-taken messages and outbound summaries (`?limit=50`) |
| `GET /v1/settings` / `PUT /v1/settings` | Inspect or update AI/assistant settings |

### Example `curl`

```bash
# Check embedded backend status
curl -H "X-API-Key: cm_your_key" http://<PHONE_IP>:8787/v1/status

# Place an AI call from your laptop or script on the same Wi-Fi
curl -X POST http://<PHONE_IP>:8787/v1/calls \
  -H "X-API-Key: cm_your_key" \
  -H "Content-Type: application/json" \
  -d '{"to":"+919876543210","ai":true,"prompt":"Confirm my appointment for 4 PM today."}'
```

---

## Project Structure

```text
app/src/main/kotlin/com/callmind/ai/
├── CallMindApplication.kt           # App bootstrap
├── agent/
│   ├── GeminiLiveCallAgent.kt       # Gemini Live WebSocket session, tools, transcripts, barge-in
│   ├── GeminiLiveProtocol.kt        # BidiGenerateContent JSON builders
│   ├── LocalMicAudioIo.kt           # Mic/speaker audio loop for No-SIM Test AI mode
│   └── PcmResampler.kt              # Streaming linear 24 kHz <-> 16 kHz mono PCM resampler
├── audio/
│   ├── CallAudioBridge.kt           # App-to-shell audio lifecycle controller
│   ├── CallAudioEngine.kt           # Shell-UID VOICE_DOWNLINK + TYPE_TELEPHONY audio loop
│   └── MediaStream.kt               # PCM frame constants & control messages
├── backend/
│   ├── CallDatabase.kt              # Embedded SQLite schema (calls, events, transcripts, messages)
│   ├── CallMindBackend.kt           # In-process backend orchestrator & REST route handlers
│   ├── EmbeddedHttpServer.kt        # Zero-dependency HTTP/1.1 + WebSocket server
│   ├── EmbeddedWebSocket.kt         # RFC 6455 frame encoder/decoder
│   ├── LocalBackendService.kt       # Foreground service keeping backend active
│   ├── Models.kt                    # Data models & defaults
│   ├── PromptBuilder.kt             # Inbound & outbound AI system prompts
│   └── SettingsStore.kt             # Private SharedPreferences persistence
├── shell/
│   ├── BootReceiver.kt              # Restarts service & audio helper after boot/update
│   ├── CallMindAdbManager.kt        # RSA keypair manager for local ADB
│   ├── PairingService.kt            # In-notification Wireless debugging pairing flow
│   ├── ShellClient.kt               # Loopback control socket client (127.0.0.1:47821)
│   ├── ShellLauncher.kt             # Launches shell-UID audio process without root/PC
│   ├── ShellRuntime.kt              # Shell attribution context for app_process
│   └── ShellServerMain.kt           # Entry point for callmind_shell process
├── telecom/
│   ├── CallCommandController.kt     # TelecomManager & background audio processing actions
│   ├── CallMindInCallService.kt     # Default-dialer InCallService integration
│   ├── CallRegistry.kt              # Active/pending call registry
│   └── CallStateMapper.kt           # Telecom state mapping
└── ui/
    ├── CallDetailActivity.kt        # Saved message, transcript & event timeline view
    ├── InCallActivity.kt            # Ringing/active/test call screen with live transcript
    ├── MainActivity.kt              # Call & AI, History, and Settings tabs
    └── TranscriptRenderer.kt        # Chat bubble transcript renderer
```

---

## Build & Test

Requires **JDK 17**, **Gradle 8.11+**, and **Android SDK 35** (`build-tools 35.0.0`).

Create `local.properties` in the project root pointing to your Android SDK:

```properties
sdk.dir=C:\\Users\\<you>\\AppData\\Local\\Android\\Sdk
```

Run unit tests and build the debug APK:

```powershell
$env:JAVA_HOME = "$env:USERPROFILE\.local\jdk-17"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
gradle testDebugUnitTest assembleDebug
```

- Output APK: `app/build/outputs/apk/debug/app-debug.apk`
- Unit tests (`app/src/test/kotlin/com/callmind/ai/CallMindCoreTest.kt`): covers PCM resampling, Gemini Live setup payloads, prompt construction, RFC 6455 WebSocket handshake/framing, and call state mapping.

---

## Compatibility & Responsible Use

- **Device audio caveat:** Capturing `VOICE_DOWNLINK` and injecting audio into `TYPE_TELEPHONY` depends on Android OEM audio HAL behavior and shell-UID `CAPTURE_AUDIO_OUTPUT` privileges; some manufacturers or OS builds may restrict call-audio injection. Use **Test AI on mic & speaker** first to verify Gemini Live connectivity, then test a call on your target device.
- **Responsible use:** Ensure you comply with local laws regarding automated phone calls, AI disclosure, and call recording/transcription consent.
