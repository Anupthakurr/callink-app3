<p align="center">
  <img src="app/src/main/res/drawable-nodpi/gocall_logo_full.png" alt="GoCall.AI — AI Calling Agent & Assistant" width="420" />
</p>

# GoCall.AI (`callink-app3`)

**An Android dialer and AI voice calling app with the entire backend embedded inside the APK.**

GoCall.AI turns an Android phone's SIM card into an autonomous AI calling assistant—placing goal-driven outbound calls, answering incoming calls with AI, handling dual-SIM selection, transcribing conversations live, and saving structured messages, recordings, and grounded business knowledge directly to on-device SQLite. No external server, no open HTTP ports, no PC, no tunnel, and no root required.

> **Verified on real hardware:** End-to-end tested on a **Redmi Note 12 5G (`22111317I`, Android 14 / dual Jio SIMs)** — embedded backend, shell-UID call audio (`uid=2000`), Dual-SIM dialing, and live Gemini Live calling confirmed working.

---

## Features

- **On-Device Contacts Browser, Call History & Manual Spam List**
  - Tap **Contacts** right beside the phone number field to browse all contacts on the device (`READ_CONTACTS`, stays 100% local on the phone) and filter by **All**, **Starred**, **Call History** (merges Android's `READ_CALL_LOG` with GoCall.AI's SQLite call history, tagging AI calls and missed/declined calls), or **Spam**.
  - **Manual-only Spam management:** Zero automatic guessing or scoring — numbers appear in **Spam** only when you explicitly tap **`Mark Spam`** on a row (or add a number with **`+ Add`** inside the **Spam** tab). Marked numbers show a rounded `SPAM` badge and flip the row button to **`Not Spam`**, stored locally on-device (`SharedPreferences`, last-10-digit matching).
- **Make AI Outbound Calls**
  - Dial any phone number with a custom **AI Call Goal** (or one-tap presets like *Book table*, *Order status*, *Reminder*, *Callback*).
  - Once the remote party answers, the embedded Gemini Live agent opens the conversation, handles back-and-forth dialogue with barge-in support, saves a structured outcome (`save_call_summary`), and hangs up politely (`end_call`).
- **Answer Incoming Calls with AI**
  - **Auto-Answer Mode:** Automatically answer incoming SIM calls after a configurable delay (`0–15s`) and act as your personal receptionist using your name and custom notes.
  - **One-Tap AI Answer:** On the incoming call screen, choose **Answer with AI**, **Answer (You)**, or **Decline**.
  - **Mid-Call Handoff & Takeover:** Tap **Hand to AI** during a live manual call to let the AI take over silently, or tap **Take over** to return call audio back to your handset (`exitBackgroundAudioProcessing`).
- **Dual-SIM Support**
  - **In-call SIM picker:** When Android Telecom requests account selection (`STATE_SELECT_PHONE_ACCOUNT`), choose `SIM 1` or `SIM 2` directly inside `InCallActivity`, with a **Remember as default SIM for future calls** toggle.
  - **Default Calling SIM in Settings:** Pre-select a preferred SIM (`Ask every time`, `SIM 1 · <carrier>`, `SIM 2 · <carrier>`) so AI calls dial immediately without stalling.
  - Automatically passes `TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE` when a preferred SIM is saved or when only one SIM is installed.
- **In-App Voice Studio (`Studio` Tab — No SIM Needed)**
  - Dedicated dark Voice Studio cockpit right inside the app to call and test your AI live over mic & speaker (or via silent typed messages) before dialing a real carrier number.
  - Switch between **Inbound Receptionist** (tests `take_message`) and **Outbound AI Call** (tests `save_call_summary`) with quick scenario chips (*Pricing QA*, *Refund policy*, *Urgent msg*, *Hinglish QA*, *Book table*).
  - Real-time animated pulsing AI orb, dual **Mic Input / AI Voice** RMS level meters, live call timer, **Mute Mic**, **Speaker / Earpiece** toggle, **Record ON/OFF** toggle, quick **Voice** chips, quick **Starting Language** switcher, live chat transcript bubbles, and instant **Saved Message / Call Summary** readout.
- **On-Device SQLite History & Transcripts**
  - Stores calls, call state events, live/completed transcripts, and AI-captured messages/summaries locally in `callmind.db`.
  - Filter by **All**, **AI calls**, **Messages**, or **Recordings**, and open any call for full chat bubbles, urgency level, callback details, and event timeline.
- **Multilingual Auto-Detection & Code-Switching**
  - **16 starting language options** in **Config → Language & Code-Switching**: *Auto-Detect (Dynamically Matches Caller's Language)*, Hindi (हिंदी), English (US / International), Maithili (मैथिली), Spanish (Español), French (Français), German (Deutsch), Japanese (日本語), Mandarin Chinese (中文), Arabic (العربية), Portuguese (Português), Russian (Русский), Italian (Italiano), Korean (한국어), Bengali (বাংলা), and Marathi (मराठी).
  - Real-time dynamic detection and code-switching (including Hinglish and mixed regional dialects) while greeting and conversing in your chosen default language.
- **Zero-Latency Business Knowledge Base Grounding**
  - Upload business documents (`.pdf`, `.docx`, `.txt`, `.md`, `.csv`, `.json`) directly in **Config → Business Knowledge Base**.
  - On-device extraction & tokenization (`pdfbox-android` for PDFs, streaming XML/ZIP for `.docx`, structured parsing for `.csv`/`.json`) stores documents in SQLite and keeps the combined context pre-built in memory (`0 ms` DB/vector-search lookup latency).
  - Automatically injects grounded business memory straight into Gemini Live's `systemInstruction` for incoming calls, outbound calls, and Mic Test AI sessions so answers on pricing, policies, menus, and support stay accurate and grounded.
  - Manage per-document ON/OFF toggles, token budget meter (`60,000` token cap), extracted text preview, and deletion directly inside **Config**.
- **Call Recording & Built-in Player**
  - **ON/OFF toggle in Config (`Call Recording`):** Enable or disable two-way recording (`caller + AI`) for outgoing AI calls, incoming AI calls, and Mic Test AI sessions. Off by default.
  - Saves sample-accurate mixed 16 kHz mono WAV files locally under `filesDir/recordings/` (with barge-in alignment and saturating Int16 clamping).
  - **Playback section (`Logs → Recordings` & Call Details):** Inline play/pause, seek bar, live timer, file size, transcript link, and delete recording control.
- **Adaptive Light & Dark Theme**
  - Royal Indigo, Electric Cyan, and Midnight Studio visual system with hero engine-status card, progress-bar setup checklist, 4-tab floating pill nav dock (`Call` · `Studio` · `Logs` · `Config`), and dark ambient In-Call & Voice Studio screens with pulsing AI orbs.

---

## Architecture

Everything runs inside one Android app process (`com.callmind.ai`) alongside its self-bootstrapped shell-UID audio helper (`callmind_shell`):

```mermaid
flowchart TB
    subgraph NET["Cellular Network and Android OS"]
        SIM["SIM 1 and SIM 2 Carrier Voice"]
        TELECOM["Android Telecom Framework"]
        ADBD["On-Device Wireless Debugging adbd TLS"]
        HAL["Audio HAL - VOICE_DOWNLINK and TYPE_TELEPHONY"]
    end

    subgraph APP["GoCall.AI App Process - com.callmind.ai"]
        subgraph UI["UI and Notification Layer"]
            MAIN["MainActivity - Call, Studio, Logs, Config"]
            CONTACTS["ContactsActivity - All, Starred, History, Manual Spam"]
            INCALL["InCallActivity - Dark Screen, SIM Picker, Live Transcript"]
            DETAIL["CallDetailActivity - WAV Player and Events"]
            NOTIF["CallNotificationManager - CallStyle and fullScreenIntent"]
            ACTION["CallNotificationActionReceiver - Decline and Hang up"]
            SPLASH["GoCallSplashView - 4s Animated Logo"]
        end

        subgraph TCTRL["Telecom Control Layer"]
            INCALLSVC["CallMindInCallService - Default Dialer"]
            REG["CallRegistry - Newest-Live Primary Selector"]
            CMD["CallCommandController - Dial, Answer, Hold, DTMF"]
            HIDDEN["HiddenApiBypass - enter/exitBackgroundAudioProcessing"]
        end

        subgraph BACKEND["Embedded Backend - LocalBackendService"]
            ORCH["CallMindBackend - Foreground Service Orchestrator"]
            DB[("SQLite callmind.db - Calls, Events, Transcripts, Messages, Docs")]
            KB["KnowledgeExtractor - PDF, DOCX, TXT, MD, CSV, JSON in RAM"]
            REC["CallRecorder - Two-Way 16 kHz Mono WAV Mixer"]
            WS["EmbeddedHttpServer - Loopback Only 127.0.0.1:47822"]
            STORE["SettingsStore and KeystoreCrypto - AES-256-GCM"]
            SEC["AppSecurity - Integrity, Cert Pin, Anti-Debug and Hook Check"]
        end

        subgraph AGENT["AI Voice Pipeline"]
            PROMPT["PromptBuilder - Multilingual and Grounded Context"]
            GEMINI["GeminiLiveCallAgent - Tools, Barge-In, Transcripts"]
            RESAMP["PcmResampler - Streaming 24 kHz to 16 kHz"]
            MIC["LocalMicAudioIo - Voice Studio Mic and Speaker"]
        end

        subgraph BOOT["Wireless ADB Bootstrap"]
            PAIR["PairingService - 6-Digit TLS Pairing Code"]
            LAUNCH["ShellLauncher - NsdManager TLS, pidof, setsid"]
            SCLIENT["ShellClient - Loopback Control 127.0.0.1:47821"]
            BRIDGE["CallAudioBridge - Shell Audio Lifecycle"]
        end
    end

    subgraph SHELL["Detached Helper Process - callmind_shell uid=2000"]
        SMAIN["ShellServerMain - Loopback JSON Control Socket"]
        SRUN["ShellRuntime - Synthetic com.android.shell Context"]
        ENGINE["CallAudioEngine - AudioRecord and AudioTrack"]
    end

    CLOUD["Google Gemini Live API - BidiGenerateContent WSS"]

    SIM <--> TELECOM
    SIM <--> HAL
    TELECOM <-->|"InCallService bind and state"| INCALLSVC
    INCALLSVC --> REG
    INCALLSVC --> NOTIF
    INCALLSVC --> ORCH
    NOTIF --> INCALL
    NOTIF --> ACTION
    ACTION --> ORCH

    MAIN --> ORCH
    MAIN --> CONTACTS
    MAIN --> DETAIL
    MAIN --> SPLASH
    CONTACTS --> ORCH
    INCALL --> ORCH
    ORCH --> CMD
    CMD -->|"Reflection"| HIDDEN
    HIDDEN -->|"Mute handset mic and speaker"| TELECOM
    CMD -->|"placeCall, answer, disconnect"| TELECOM

    ORCH <--> DB
    ORCH --> KB
    KB -->|"0 ms RAM lookup"| PROMPT
    STORE <--> ORCH
    SEC -->|"Startup check"| ORCH
    PROMPT --> GEMINI
    GEMINI <-->|"WSS TLS"| CLOUD
    GEMINI --> RESAMP
    RESAMP -->|"20 ms PCM frames"| WS
    RESAMP --> REC
    REC --> DB
    MIC <-->|"No-SIM Voice Studio"| GEMINI

    PAIR -->|"Pair once"| ADBD
    LAUNCH -->|"Discover and launch app_process"| ADBD
    ADBD -->|"Spawns uid=2000"| SMAIN
    BRIDGE --> SCLIENT
    SCLIENT <-->|"Token auth JSON - 127.0.0.1:47821"| SMAIN
    SMAIN --> SRUN
    SMAIN --> ENGINE
    HAL <-->|"VOICE_DOWNLINK and TYPE_TELEPHONY"| ENGINE
    ENGINE <-->|"Token auth PCM WS - 127.0.0.1:47822"| WS
    WS --> REC
    WS --> GEMINI

    classDef netNode fill:#F59E0B,stroke:#B45309,color:#FFFFFF,stroke-width:1.5px
    classDef uiNode fill:#0284C7,stroke:#0369A1,color:#FFFFFF,stroke-width:1.5px
    classDef tctrlNode fill:#7C3AED,stroke:#5B21B6,color:#FFFFFF,stroke-width:1.5px
    classDef backendNode fill:#059669,stroke:#047857,color:#FFFFFF,stroke-width:1.5px
    classDef secNode fill:#0F172A,stroke:#475569,color:#F8FAFC,stroke-width:1.5px
    classDef agentNode fill:#0891B2,stroke:#0E7490,color:#FFFFFF,stroke-width:1.5px
    classDef bootNode fill:#EA580C,stroke:#C2410C,color:#FFFFFF,stroke-width:1.5px
    classDef shellNode fill:#E11D48,stroke:#BE123C,color:#FFFFFF,stroke-width:1.5px
    classDef cloudNode fill:#4F46E5,stroke:#312E81,color:#FFFFFF,stroke-width:2.5px

    class SIM,TELECOM,ADBD,HAL netNode
    class MAIN,CONTACTS,INCALL,DETAIL,NOTIF,ACTION,SPLASH uiNode
    class INCALLSVC,REG,CMD,HIDDEN tctrlNode
    class ORCH,DB,KB,REC,WS backendNode
    class STORE,SEC secNode
    class PROMPT,GEMINI,RESAMP,MIC agentNode
    class PAIR,LAUNCH,SCLIENT,BRIDGE bootNode
    class SMAIN,SRUN,ENGINE shellNode
    class CLOUD cloudNode

    style NET fill:#FEF3C7,stroke:#D97706,stroke-width:2px,color:#78350F
    style APP fill:#EEF2FF,stroke:#4F46E5,stroke-width:2.5px,color:#1E1B4B
    style UI fill:#E0F2FE,stroke:#0284C7,stroke-width:1.5px,color:#0C4A6E
    style TCTRL fill:#F3E8FF,stroke:#7C3AED,stroke-width:1.5px,color:#3B0764
    style BACKEND fill:#ECFDF5,stroke:#059669,stroke-width:1.5px,color:#064E3B
    style AGENT fill:#ECFEFF,stroke:#0891B2,stroke-width:1.5px,color:#164E63
    style BOOT fill:#FFF7ED,stroke:#EA580C,stroke-width:1.5px,color:#7C2D12
    style SHELL fill:#FFF1F2,stroke:#E11D48,stroke-width:2px,color:#881337
```

### Live AI Call Sequence (Incoming, Outbound & Barge-In)

```mermaid
%%{init: {'theme': 'base', 'themeVariables': { 'actorBkg': '#4F46E5', 'actorTextColor': '#FFFFFF', 'actorBorder': '#312E81', 'signalColor': '#0891B2', 'signalTextColor': '#0F172A', 'labelBoxBkgColor': '#EEF2FF', 'labelBoxBorderColor': '#4F46E5', 'labelTextColor': '#1E1B4B', 'loopTextColor': '#065F46', 'noteBkgColor': '#FEF3C7', 'noteTextColor': '#78350F', 'noteBorderColor': '#D97706', 'activationBkgColor': '#CFFAFE', 'activationBorderColor': '#0891B2', 'sequenceNumberColor': '#FFFFFF' }}}%%
sequenceDiagram
    autonumber
    actor Caller as Caller on SIM
    participant Telecom as Android Telecom
    participant InCall as CallMindInCallService
    participant Notif as CallStyle Notification
    participant Backend as CallMindBackend
    participant Shell as callmind_shell uid=2000
    participant Gemini as Gemini Live WSS

    Caller->>Telecom: Incoming or answered call
    Telecom->>InCall: onCallAdded and state RINGING
    InCall->>Notif: Post CallStyle with fullScreenIntent
    InCall->>Backend: onCallAdded - log call to SQLite
    Note over Notif,Backend: User taps AI Answer or auto-answer timer fires
    Backend->>Telecom: answer call and enterBackgroundAudioProcessing
    Telecom-->>InCall: state AUDIO_PROCESSING - handset stays silent
    Backend->>Gemini: Connect WSS with grounded KB and language prompt
    Backend->>Shell: Start stream via 127.0.0.1:47821 with token
    Shell->>Backend: Attach PCM WebSocket 127.0.0.1:47822
    Gemini-->>Backend: setupComplete
    loop Every 20 ms - 16 kHz mono s16le PCM
        Caller->>Shell: Voice captured from VOICE_DOWNLINK
        Shell->>Backend: Forward 640-byte PCM frame
        Backend->>Gemini: Stream caller audio and record WAV
        Gemini-->>Backend: AI speech 24 kHz PCM
        Backend->>Shell: Resampled 16 kHz PCM and record WAV
        Shell->>Caller: Inject speech into TYPE_TELEPHONY
    end
    Note over Backend,Gemini: Caller interrupts - flush playback queue immediately
    Gemini-->>Backend: save_call_summary or take_message then end_call
    Backend->>Telecom: disconnect call
    Telecom->>InCall: onCallRemoved or onUnbind
    InCall->>Backend: Clear CallRegistry, stop shell audio, save WAV
```

### How Call Audio Routing Works
- When a call runs in **AI mode**, `CallMindInCallService` places the call into Android's background audio processing state (`enterBackgroundAudioProcessing()`) so the handset speaker and mic stay silent.
- A detached shell-UID worker process (`callmind_shell`, launched on-device via Wireless debugging with `nohup setsid` and tracked safely via `pidof` — no PC or root needed) captures `VOICE_DOWNLINK` (caller audio) and injects AI speech into `AudioDeviceInfo.TYPE_TELEPHONY` (call uplink) as 16 kHz mono 16-bit PCM frames over the authenticated loopback WebSocket (`127.0.0.1:47822`).
- Local ADB discovery uses `connectTls()` with a direct `NsdManager` TLS fallback (`_adb-tls-connect._tcp`) so it works reliably across Android 14+ OEM builds.
- For **manual calls**, background audio processing is skipped so the phone works as a normal dialer.

### How GoCall.AI Handles Android Call-Audio Restrictions (and Why It Uses Wireless Debugging)

#### 1. The Android Restriction
Modern Android versions block regular apps from tapping into cellular voice calls directly:
- Capturing the remote caller's audio (`MediaRecorder.AudioSource.VOICE_DOWNLINK`) requires the privileged **`CAPTURE_AUDIO_OUTPUT`** permission.
- Routing/injecting synthetic audio into the cellular call uplink (`AudioDeviceInfo.TYPE_TELEPHONY`) requires privileged system/shell audio capabilities (and `MODIFY_PHONE_STATE` for telephony-level control).
- Normal APK apps cannot be granted these permissions from Play Store or user permission popups — Android reserves them for system components and the **`shell` user (`uid=2000`)**.

#### 2. Why GoCall.AI Uses Built-In Wireless Debugging
Instead of asking users to **root the phone**, **unlock the bootloader**, **keep a PC plugged in**, or **install a separate helper app**, GoCall.AI uses Android's standard user-authorized **Wireless debugging** (`adbd`) interface on loopback (`127.0.0.1`):
- **Explicit user consent:** You pair once using Android's own 6-digit pairing code dialog inside Developer options (`PairingService.kt` + `libadb-android`).
- **One-time pairing, once per reboot on Wi-Fi:** Android stops Wireless debugging and any shell child process on reboot. Reconnecting to Wi-Fi once starts `callmind_shell` again; after that, AI calls work on **mobile data** too until the next reboot.
- **No PC required:** The app discovers your phone's own TLS ADB endpoint on-device via `connectTls()` with a direct `NsdManager` fallback (`_adb-tls-connect._tcp`).
- **Optional auto-resume:** Granting `WRITE_SECURE_SETTINGS` once via ADB lets GoCall.AI turn Wireless debugging back on automatically after reboot on supported devices.

#### 3. Step-by-Step How It Works Under the Hood
1. **Bootstrap (`ShellLauncher.kt`):** After pairing, GoCall.AI connects to its own `adbd` over `127.0.0.1`, cleans up any stale `callmind_shell` process safely via `pidof` (avoiding `pkill -f` self-kill issues on Android 14), and launches `ShellServerMain` via `app_process` + `nohup setsid` running under **`uid=2000` (`shell`)**. Startup diagnostics go to `/data/local/tmp/callmind_shell.log`.
2. **Authenticated Control Channel (`127.0.0.1:47821`):** `ShellServerMain` binds strictly to loopback (`SO_REUSEADDR`) and accepts newline-delimited JSON commands (`ping`, `start`, `stop`, `exit`) protected by a random per-install token.
3. **Silent Call Audio Bridge (`CallAudioEngine.kt`):** When an AI call becomes active, `CallMindInCallService` calls `enterBackgroundAudioProcessing()` so the handset speaker/mic stay quiet, and tells `callmind_shell` to open:
   - `AudioRecord` on **`VOICE_DOWNLINK`** (`16 kHz` mono PCM) to read the remote caller's voice.
   - `AudioTrack` routed to **`AudioDeviceInfo.TYPE_TELEPHONY`** to inject the AI's voice directly into the call uplink.
4. **Loopback Media Stream (`ws://127.0.0.1:47822/v1/device-media`):** `CallAudioEngine` exchanges `20 ms` PCM frames (`640` bytes each) with `CallMindBackend` over a token-authenticated loopback WebSocket. `CallMindBackend` streams them directly to Gemini Live (`WSS`).
5. **Security & Isolation:** Both internal ports (`47821` and `47822`) listen **only on `127.0.0.1`** and reject requests without the generated internal token. Regular **manual calls** never enter background audio processing and never touch `callmind_shell`.

#### 4. How GoCall.AI Uses `AndroidHiddenApiBypass`
Starting in **Android 9 (API 28)**, Android's runtime (ART) blocks normal Java reflection on internal, non-SDK ("hidden") framework methods and fields. GoCall.AI includes the open-source **`org.lsposed.hiddenapibypass:hiddenapibypass:6.1`** library (Apache 2.0, published by the LSPosed team — first released April 2021; `6.1` released February 2025).

> **No root or LSPosed app required:** GoCall.AI does **not** install or require LSPosed, Magisk, or root. It only bundles this standalone library on normal, non-rooted phones.

- **How it works:** Android keeps an internal method, `VMRuntime.setHiddenApiExemptions(String[])`, which tells ART to stop blocking hidden-API lookups for specified class prefixes. Because that method is itself hidden, `AndroidHiddenApiBypass` uses low-level JVM/ART internals (such as `sun.misc.Unsafe` / direct method-stub layout) to invoke it and add those prefixes to the current process's allow list.
- **Calling a hidden API does *not* grant extra permissions:** Real Android security still lives outside the app process (Linux UIDs, SELinux, and system services). `HiddenApiBypass` only unlocks calling internal methods that the app's identity is already permitted to use — which is why `enterBackgroundAudioProcessing()` works only because GoCall.AI is set as the **Default Phone app**, and `VOICE_DOWNLINK` / `TYPE_TELEPHONY` work only inside the user-paired **`shell` (`uid=2000`)** helper.
- **Exact places GoCall.AI uses it:**
  - `CallCommandController.kt` — exempts `"Landroid/telecom/Call;"` (once per process) to invoke `Call.enterBackgroundAudioProcessing()` (silences the handset mic/speaker during AI calls) and `Call.exitBackgroundAudioProcessing(boolean)` (returns audio to the handset on **Take over**).
  - `ShellLauncher.kt` — exempts `"L"` while initializing the local `libadb-android` / Conscrypt Wireless debugging client.
  - Inside the detached `callmind_shell` (`uid=2000`) process, reflection is also used in `ShellRuntime.kt` (`android.app.ActivityThread` & `ContextWrapper.mBase` to attach a synthetic `com.android.shell` context for `audioserver`) and `CallAudioEngine.kt` (`AudioManager.getDevicesStatic` to locate `AudioDeviceInfo.TYPE_TELEPHONY`).

#### 5. How Future Android Versions Could Stop It — and How Bypass Libraries Adapt
Because this relies on internal ART behavior and privileged `shell` capabilities rather than guaranteed public SDK APIs, future Android updates can disrupt it in two ways:
- **Short-term runtime tightening:** Google can close the specific ART/memory mechanism a bypass version uses (Android already logs: `VMRuntime.setHiddenApiExemptions() was called more than once. In a future Android release that will either be no-op or throw an exception.`). When that happens, users who upgrade early may see failures until the library and app are updated.
- **Locking or removing the underlying feature itself:** Even if a bypass library continues unlocking hidden methods, Android or an OEM could delete `enterBackgroundAudioProcessing()`, tighten `shell` (`uid=2000`) access to `VOICE_DOWNLINK` / `TYPE_TELEPHONY`, or change the audio HAL — which no reflection bypass library can override.

When Google tightens ART itself (rather than removing the target method or `shell` permission), maintainers of `AndroidHiddenApiBypass` typically develop a new workaround by:
1. **Reading AOSP source code:** Android's core OS (**AOSP**) is open source (`cs.android.com`), so maintainers can inspect both `@hide` APIs and the exact ART hidden-API enforcement code and restriction lists.
2. **Testing early on Android Developer Previews / Betas:** New Android releases ship publicly months ahead of rollout, allowing maintainers to spot broken assumptions and test updated techniques before general availability.
3. **Inspecting OEM firmware when needed:** For vendor-specific behavior (e.g., Xiaomi/Samsung changes outside AOSP), developers examine device system framework JARs directly.
4. **Shipping a new library version:** Updates are published incrementally (e.g., `1.0` → `6.1` across Android 9–15+); GoCall.AI then bumps the dependency and releases an updated APK.

> **Compatibility note:** Because this relies on standard Android `shell` privileges plus OEM audio HAL support for `VOICE_DOWNLINK` / `TYPE_TELEPHONY`, behavior can vary by manufacturer and Android version. End-to-end two-way AI call audio is verified on **Redmi Note 12 5G (`22111317I`, Android 14)**.

### Call Latency & Real-Time Pipeline

GoCall.AI is architected to eliminate extra server hops and lookup stalls on every turn:

| Stage | Behavior / Value | Source |
|---|---|---|
| **Loopback call-audio framing** | `20 ms` frames (`16 kHz` mono s16le PCM, `320` samples / `640` bytes) over `ws://127.0.0.1:47822` | `MediaStream.kt` |
| **Knowledge base grounding** | **`0 ms` per-turn lookup** — documents are pre-extracted, tokenized, kept in memory, and injected once into `setup.systemInstruction` (no vector DB or RAG query during calls) | `CallMindBackend.kt`, `KnowledgeExtractor.kt` |
| **AI transport** | Direct on-device WebSocket (`WSS`) to Gemini Live `BidiGenerateContent` with no intermediate cloud backend or tunnel | `GeminiLiveCallAgent.kt` |
| **Audio resampling** | Streaming linear `24 kHz → 16 kHz` PCM resampler producing `20 ms` output frames continuously | `PcmResampler.kt` |
| **Barge-in interruption** | Immediate playback queue flush (`{"type":"clear"}` + `clearPlayback()`) on Gemini `interrupted` event | `GeminiLiveCallAgent.kt`, `LocalMicAudioIo.kt` |
| **Greeting trigger delay** | `50 ms` (incoming / Voice Studio) · `300 ms` (outbound) after both `setupComplete` and audio path are live | `GeminiLiveCallAgent.kt` |

> **What affects real-world response time:** End-to-end spoken turnaround is not fixed inside the app—it depends mainly on your mobile data / Wi-Fi round-trip to Gemini Live, the selected model's voice activity detection (VAD) & generation speed, and your phone's carrier audio HAL buffering. No synthetic benchmark numbers are claimed here; use the **`Studio`** tab to feel actual live latency on your network before placing a SIM call.

---

## Screens & Controls

1. **Call Tab (Home)**
   - **Phone Readiness checklist:** Guides through Default phone app, Call audio helper (with inline failure reason, **Open Developer options**, and **Re-pair** dialogs), Gemini API key, and Battery optimization exemption. Collapses into a single ready bar once all 4 pass.
   - **Launch a Call composer:** Phone number pill + **`Contacts`** button, AI Call Goal box + quick presets, **Start AI Call**, **Manual Dial**, and **Voice Studio**.
   - **AI Receptionist toggle:** Quick ON/OFF switch for automatic incoming AI call handling (shows grounded doc count when active).
2. **Contacts, Call History & Spam (`ContactsActivity`)**
   - Filter between **`All`**, **`Starred`**, **`Call History`** (merges Android's `READ_CALL_LOG` with GoCall.AI's SQLite calls), and **`Spam`** (live count + **`+ Add`** manual number entry — 100% local via `SpamClassifier.kt`, zero automatic classification).
   - Two-row cards give names and phone numbers full width, display a rounded `SPAM` badge on marked numbers, and expose **`AI Call`** (inline goal dialog + presets), **`Call`**, and **`Mark Spam` / `Not Spam`** buttons on every row.
   - Search instantaneously by name or phone digits, or tap any row to select it straight into the dialer composer.
3. **Studio Tab (In-App Voice Studio)**
   - Always-dark testing stage with live pulsing orb (`VoicePulseView`), dual **Mic Input / AI Voice** RMS level meters, call timer, **Mute Mic**, **Speaker / Earpiece**, and **Rec: ON/OFF** toggles.
   - Simulate **Inbound Receptionist** or **Outbound AI Call**, switch **Voice** and **Starting Language** inline, inspect live transcript bubbles & saved tool output (`take_message` / `save_call_summary`), or send silent typed test turns.
4. **In-Call Screen (`InCallActivity`)**
   - Always-dark Midnight Studio call screen with pulsing AI orb, caller number, call timer, live status banner, and scrolling transcript bubbles.
   - **Dual-SIM picker:** Appears automatically when Telecom requires SIM selection, with **Remember as default SIM for future calls**.
   - Incoming ringing actions: **Answer with AI**, **Answer (You)**, **Decline**.
   - Active call actions: **Hand to AI / Take over**, **Hold / Resume**, **DTMF Keypad**, **End call**.
5. **Logs Tab & Call Details (`CallDetailActivity`)**
   - Filter between **`All`**, **`AI calls`**, **`Messages`**, and **`Recordings`**.
   - Inline WAV audio player (Play/Pause, seek bar, live timer, file size, transcript link, delete), saved AI outcomes/messages, full transcript bubbles, and Telecom/AI event log.
6. **Config Tab (Settings)**
   - **Voice AI Engine:** Gemini API key, model (`gemini-3.8-live`, `gemini-live-1`, `gemini-2.5-flash-native-audio-preview-09-2025`, or custom), voice (`Kore`, `Puck`, `Charon`, `Fenrir`, `Aoede`), max call duration (`1–30` min).
   - **Receptionist & SIM:** Auto-answer toggle, answer delay (`0–15s`), your name, notes AI may share, optional outbound opening line, and **Calling SIM (Dual-SIM)** selector.
   - **Language & Code-Switching:** 16 starting language options (default `Auto-Detect`) with real-time dynamic code-switching (including Hinglish).
   - **Call Recording:** Two-way WAV recording ON/OFF toggle, live count & disk usage, and **Open recordings** shortcut.
   - **Business Knowledge Base:** Upload `.pdf`, `.docx`, `.txt`, `.md`, `.csv`, or `.json` files straight into zero-latency in-memory ground context (`60,000`-token budget bar, per-doc enable/pause switch, preview, and delete).
   - **Call-Audio Helper Recovery:** One-tap **Restart call-audio helper** button right above **Save Settings**. No external HTTP/REST server or port `8787` is opened on the phone.

---

## Requirements & First-Time Setup

### Requirements
- **Android 10+** (`minSdk = 29`, `targetSdk = 35`) with an active SIM card
- **Gemini API key** from Google AI Studio (`aistudio.google.com`)
- **Wi-Fi connection (once per reboot)** for Android's built-in Wireless debugging bootstrap (mobile data works afterwards until reboot)

### Setup Steps on the Phone
1. Install `app-debug.apk`.
2. Open **GoCall.AI** and complete the 4 setup items on the **Call** tab:
   - **1. Default phone app:** Tap **Set** and select **GoCall.AI**.
   - **2. Call audio helper:** While on Wi-Fi, tap **Set up**, enable **Developer options → Wireless debugging**, tap **Pair device with pairing code**, and enter the 6-digit code in the notification reply.
   - **3. Gemini Live API key:** Open **Config**, paste your Gemini API key, configure your name/voice/model (and preferred SIM on dual-SIM phones), and tap **Save Settings**.
   - **4. Background running:** Tap **Allow** to exempt the app from battery sleep so background auto-answer stays active.
3. *(Xiaomi / MIUI / HyperOS devices)*:
   - To install via `adb install`, enable **Developer options → Install via USB** (keep the phone unlocked to accept the confirmation popup), or copy the APK and install it from File Manager.
   - Enable **Developer options → USB debugging (Security settings)** or grant `WRITE_SECURE_SETTINGS` once via ADB (`adb shell pm grant com.callmind.ai android.permission.WRITE_SECURE_SETTINGS`) so the app can re-enable Wireless debugging automatically when needed.
   - In App Info → **Battery saver**, select **No restrictions** (and enable **Autostart** if needed) so background calls aren't throttled.

---

## Troubleshooting

- **Call stays on "Calling..." and the other phone never rings (Dual-SIM):**
  - Phones with two SIMs and no OS default calling SIM wait in `STATE_SELECT_PHONE_ACCOUNT`. Select **SIM 1** or **SIM 2** in the in-call picker (enable **Remember as default SIM**), or set **Calling SIM (Dual-SIM)** in **Config**.
- **Call audio helper shows `Stopped` or fails to start:**
  - Tap **Start** to see the exact reason dialog. Ensure **Wireless debugging** is turned ON in Developer options and the phone is connected to Wi-Fi.
  - If you reinstalled the app cleanly or revoked debugging keys, tap **Re-pair** in the dialog and pair once again with a 6-digit code.
  - Over USB/ADB, you can inspect startup diagnostics in `/data/local/tmp/callmind_shell.log` and `adb logcat -s ShellLauncher CallMindShell CallAudioBridge`.
- **`INSTALL_FAILED_USER_RESTRICTED` on Xiaomi / MIUI / HyperOS:**
  - Turn on **Developer options → Install via USB** and keep the phone unlocked to tap **Install** when prompted (or install the APK manually from File Manager).
- **Audio plays on the handset instead of silently through AI:**
  - Confirm **GoCall.AI** is set as the **Default phone app** (Setup Step 1) and **Call audio helper** shows ready.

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
│   ├── CallAudioBridge.kt           # App-to-shell audio lifecycle & status checks
│   ├── CallAudioEngine.kt           # Shell-UID VOICE_DOWNLINK + TYPE_TELEPHONY audio loop
│   ├── CallRecorder.kt              # Two-way 16 kHz mono WAV call recorder & mixer
│   └── MediaStream.kt               # PCM frame constants & control messages
├── backend/
│   ├── CallDatabase.kt              # Embedded SQLite schema (calls, events, transcripts, messages, knowledge_docs)
│   ├── CallMindBackend.kt           # In-process backend orchestrator, ground-memory cache & SIM selection
│   ├── EmbeddedHttpServer.kt        # Loopback-only HTTP/1.1 + WebSocket server (127.0.0.1:47822 media stream)
│   ├── EmbeddedWebSocket.kt         # RFC 6455 frame encoder/decoder
│   ├── KnowledgeExtractor.kt        # On-device .pdf/.docx/.txt/.md/.csv/.json text extractor & tokenizer
│   ├── LocalBackendService.kt       # Foreground service keeping backend active
│   ├── Models.kt                    # Data models & defaults (incl. KnowledgeDoc & recording fields)
│   ├── PromptBuilder.kt             # Inbound & outbound AI system prompts with grounded knowledge block
│   └── SettingsStore.kt             # Keystore-backed SharedPreferences persistence
├── security/
│   ├── AppSecurity.kt               # Runtime integrity, cert-pin, debugger & hook checks
│   └── KeystoreCrypto.kt            # Android Keystore AES-256-GCM encryption for stored secrets
├── shell/
│   ├── BootReceiver.kt              # Restarts service & audio helper after boot/update
│   ├── CallMindAdbManager.kt        # RSA keypair manager for local ADB
│   ├── PairingService.kt            # In-notification Wireless debugging pairing flow
│   ├── ShellClient.kt               # Loopback control socket client (127.0.0.1:47821)
│   ├── ShellLauncher.kt             # pidof/setsid shell launcher + NSD TLS discovery fallback
│   ├── ShellRuntime.kt              # Shell attribution context for app_process
│   └── ShellServerMain.kt           # Entry point for callmind_shell process (SO_REUSEADDR)
├── telecom/
│   ├── CallCommandController.kt     # TelecomManager, Dual-SIM & audio-processing control
│   ├── CallMindInCallService.kt     # Default-dialer InCallService + CallStyle notification lifecycle
│   ├── CallNotificationActionReceiver.kt # Background Decline / Hang up notification actions
│   ├── CallNotificationManager.kt   # CallStyle + fullScreenIntent incoming/ongoing call alerts
│   ├── CallRegistry.kt              # Active/pending call registry (newest-live primary selector)
│   ├── CallStateMapper.kt           # Telecom state mapping
│   ├── PhoneContacts.kt             # On-device contacts & merged call history reader
│   └── SpamClassifier.kt            # Local manual spam list (Mark Spam / Not Spam)
└── ui/
    ├── CallAudioPlayer.kt           # Single-instance WAV playback controller
    ├── CallDetailActivity.kt        # Recording player, saved message, transcript & events
    ├── ContactsActivity.kt          # All / Starred / Call History / Spam browser with AI, manual call & Mark Spam
    ├── GoCallSplashView.kt          # 4-second native 60/120 FPS GoCall logo launch animation
    ├── InCallActivity.kt            # Ringing/active call screen, SIM picker & live transcript
    ├── MainActivity.kt              # Call, Studio, Logs, and Config tabs
    ├── TranscriptRenderer.kt        # Chat bubble transcript renderer (light & dark)
    └── VoicePulseView.kt            # Live harmonic waveform & RMS-reactive orb view
```

### Exported Loading Animation Assets (`assets/loading-animation/`)
- `gocall_loading_1080p_60fps.mp4` — `1920×1080`, `60 FPS`, `4.000s`, H.264 on pure `#FFFFFF` white
- `gocall_loading_transparent.webm` — `1920×1080`, `60 FPS`, VP9 with real alpha transparency (`alpha_mode=1`)
- `gocall_loading_preview.gif` — `720×405`, `30 FPS`, looping preview GIF
- `gocall_loading_lottie.json` — Lottie v5.7.4 JSON embedding lossless RGBA PNG logo layers

---

## Security & Anti-Reverse-Engineering Hardening

No client-side Android APK can be made mathematically impossible to inspect on a rooted device, so GoCall.AI uses layered defense-in-depth to sharply raise the cost of decompilation, tampering, repackaging, and data extraction:

- **R8 Obfuscation & Shrinking (`release`):** Full minification, resource shrinking, `-repackageclasses 'g'`, `-overloadaggressively`, renamed source attributes, and stripped `Log.v/d/i` calls (`app/proguard-rules.pro`). Keeps `ShellServerMain`, Android components, and reflected crypto/PDF/ADB libraries intact.
- **Android Keystore AES-256-GCM Encryption:** `gemini_api_key` and `internal_token` are encrypted at rest with a hardware-backed Keystore key (`KeystoreCrypto.kt`, automatic one-way migration from legacy plaintext preferences).
- **Runtime Integrity & Anti-Tamper (`AppSecurity.kt`):** Verifies package name, optional pinned signing certificate SHA-256 (`EXPECTED_CERT_SHA256`), `FLAG_DEBUGGABLE` tampering, attached debuggers, `/proc/self/status` `TracerPid`, and dynamic instrumentation markers (e.g., Frida/Xposed/Substrate via XOR-obfuscated checks) in release builds. Refuses to start the embedded backend if tampered.
- **Network & Backup Hardening:** `network_security_config.xml` forces HTTPS/WSS globally and allows cleartext strictly on `127.0.0.1` / `localhost`. `allowBackup="false"`, `fullBackupContent="false"`, and `data_extraction_rules.xml` block cloud/USB extraction of SQLite DB, recordings, and keys.
- **Externalized Release Signing:** Build a hardened, signature-pinned release APK without committing any keystore or secret:

```powershell
$env:GOCALL_KEYSTORE_PATH = "C:\path\to\gocall-release.jks"
$env:GOCALL_KEYSTORE_PASSWORD = "..."
$env:GOCALL_KEY_ALIAS = "gocall"
$env:GOCALL_KEY_PASSWORD = "..."
$env:GOCALL_CERT_SHA256 = "YOUR_SIGNING_CERT_SHA256_HEX"
gradle assembleRelease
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
- Unit tests (`app/src/test/kotlin/com/callmind/ai/CallMindCoreTest.kt`, **22 tests passing**): covers PCM resampling, Gemini Live setup payloads, prompt construction (including knowledge base grounding & multilingual adaptation), RFC 6455 WebSocket handshake/framing, call state mapping, two-way WAV recording & mix clamping, `.txt`/`.md`/`.csv`/`.json`/`.docx`/`.pdf` document extraction, RMS level metering, contacts/call-history merging & filtering, anti-tamper/integrity security checks, manual spam list filtering, incoming-call `CallStyle` notification selection, live-call registry priority, and transient network reconnect eligibility.

---

## Compatibility & Responsible Use

- **Device audio caveat:** Capturing `VOICE_DOWNLINK` and injecting audio into `TYPE_TELEPHONY` depends on Android OEM audio HAL behavior and shell-UID `CAPTURE_AUDIO_OUTPUT` privileges; some manufacturers or OS builds may restrict call-audio injection. Tested end-to-end on Redmi Note 12 5G (Android 14). Use **Test AI on mic & speaker** first to verify Gemini Live connectivity, then test a call on your target device.
- **Responsible use:** Ensure you comply with local laws regarding automated phone calls, AI disclosure, and call recording/transcription consent.
