<p align="center">
  <img src="app/src/main/res/drawable-nodpi/gocall_logo_full.png" alt="GoCall.AI — AI Calling Agent & Assistant" width="420" />
</p>

# GoCall.AI (`callink-app3`)

**An Android dialer and AI voice calling app with the entire backend embedded inside the APK.**

GoCall.AI turns an Android phone's SIM card into an autonomous AI calling assistant—placing goal-driven outbound calls, answering incoming calls with AI, handling dual-SIM selection, transcribing conversations live, and saving structured messages, recordings, and grounded business knowledge directly to on-device SQLite. No external server, no open HTTP ports, no PC, no tunnel, and no root required.

> **Verified on real hardware:** End-to-end tested on a **Redmi Note 12 5G (`22111317I`, Android 14 / dual Jio SIMs)** and an **iQOO Z7 5G (`I2223`, Android 15 / Funtouch OS 15)** — embedded backend, shell-UID call audio (`uid=2000`) over Binder socketpair FD, Dual-SIM dialing, and live multi-turn Gemini Live calling confirmed working.

### Download Signed Release APK

- **Latest release (`v1.0.0`, `9.3 MB`):** [gocall-1.0.0.apk](https://pub-e3ff3e23e43e47858ba1879a2c13f95e.r2.dev/gocall-1.0.0.apk) (hosted on Cloudflare R2, signed APK v2/v3, `DEBUGGABLE` off, R8 + NDK hardened)
- **APK SHA-256:** `63D46E0D75E052AD79B20371ED3222AC3A56DA3DE56222FC4975813D5382428D`
- **Signing cert SHA-256:** `1A80B548DB2BEC01B9A5E670A1C09FCB79A4F6D29D709260DF7FE53350319F64`
- **In-app update feed:** `https://pub-e3ff3e23e43e47858ba1879a2c13f95e.r2.dev/version.json`

---

## Features

- **On-Device Contacts Browser, Call History & Manual Spam List**
  - Tap **Contacts** right beside the phone number field to browse all contacts on the device (`READ_CONTACTS`, stays 100% local on the phone) and filter by **All**, **Starred**, **Call History** (merges Android's `READ_CALL_LOG` with GoCall.AI's SQLite call history, tagging AI calls and missed/declined calls), or **Spam**.
  - **Manual-only Spam management:** Zero automatic guessing or scoring — numbers appear in **Spam** only when you explicitly tap **`Mark spam`** on a row (or add a number with **`Add`** inside the **Spam** tab). Marked numbers show a rounded `Spam` badge and flip the row button to **`Not spam`**, stored locally on-device (`SharedPreferences`, last-10-digit matching).
- **Missed Call Notifications & Home-Screen Badge**
  - Posts standard Android missed-call notifications (`gocall_missed_calls_v1`, `CATEGORY_MISSED_CALL` on Android 12+, lock-screen visible, home-screen app-icon badge) for unanswered, unrejected incoming calls using a separate ID range (`12000–16095`) so canceling active call alerts never clears missed alerts.
  - Includes a one-tap **`Call back`** action (`ACTION_CALLBACK`) and opens directly to the **Logs** tab when tapped.
- **Screen-Off AI Auto-Answer Reliability**
  - Acquires a `PARTIAL_WAKE_LOCK` (timeout scaled to `maxCallMinutes + 2`) and `WifiManager.WifiLock` (`WIFI_MODE_FULL_LOW_LATENCY`) when auto-answer is scheduled or an AI call starts, releasing both cleanly when the call ends.
  - Includes a `10s` Gemini Live `setupComplete` watchdog with bounded auto-reconnect (`800 / 1600 / 2800 ms`) and records `ai.ws_open`, `ai.setup_complete`, `ai.setup_timeout`, and `ai.reconnecting` timing events in `call_events`.
- **AI Sales Calling Queue (`Sales` Tab)**
  - Import multiple opted-in leads at once by pasting numbers (plain list, comma/semicolon lists, `Name, Number`, `Name - Number`) or uploading `.csv` (auto-detects phone/name/note columns), `.txt`, or `.vcf` vCards (`LeadImporter.kt`), with automatic last-10-digit deduplication and invalid/spam counters.
  - Upload dedicated campaign scheme documents (`sales_scheme_docs` in SQLite v4) with an optional toggle to also include the global Business Knowledge Base.
  - Dials one lead at a time (`SalesQueueManager.kt`) with a configurable delay (`5–120s`, default `10s`), **Skip Spam-marked numbers** ON by default, **Pause / Resume / Skip / Call now / Stop / Retry failed / Clear** controls, honest AI disclosure (`PromptBuilder.salesPrompt`), and automatic status tracking (`interested`, `callback_requested`, `not_interested`, `do_not_call`, `voicemail`, `no_answer`, `failed`, `completed`).
- **Make AI Outbound Calls**
  - Dial any phone number with a custom **AI Call Goal** (or one-tap presets like *Book table*, *Order status*, *Reminder*, *Callback*).
  - Once the remote party answers, the embedded Gemini Live agent opens the conversation, handles back-and-forth dialogue with barge-in support, saves a structured outcome (`save_call_summary`), and keeps the call open until the other person is ready to end it.
- **Caller-Consent AI Hang-Up Guard & Cancel-on-Speech**
  - Saving a message or summary never ends the call on its own. AI-initiated `end_call()` is allowed only on terminal outcomes (`voicemail`, `do_not_call`, `dnc`, `opt_out`, `not_interested`, `declined`, `wrong_number`) or when the caller's latest utterance contains an explicit English, Hindi, or Hinglish goodbye, nothing-else, hang-up, or decline phrase.
  - Ambiguous replies (`"yes"`, `"yeah"`, `"haan"`, `"ja"`, `"okay"`, `"ठीक है।"`) never trigger hang-up, and speaking or interrupting while a goodbye timer is pending immediately cancels it (except for `voicemail`).
  - Records `ai.hangup_blocked`, `ai.hangup_scheduled`, `ai.hangup_canceled`, and `ai.max_duration` events in `call_events`.
- **Answer Incoming Calls with AI**
  - **Auto-Answer Mode:** Automatically answer incoming SIM calls after a configurable delay (`0–15s`) and act as your personal receptionist using your name and custom notes.
  - **One-Tap AI Answer:** On the incoming call screen, choose **Answer with AI**, **Answer (You)**, or **Decline**.
  - **Mid-Call Handoff & Takeover:** Tap **Hand to AI** during a live manual call to let the AI take over silently, or tap **Take over** to return call audio back to your handset (`exitBackgroundAudioProcessing`).
- **Dual-SIM Support**
  - **In-call SIM picker:** When Android Telecom requests account selection (`STATE_SELECT_PHONE_ACCOUNT`), choose `SIM 1` or `SIM 2` directly inside `InCallActivity`, with a **Remember as default SIM for future calls** toggle.
  - **Default Calling SIM in Settings:** Pre-select a preferred SIM (`Ask every time`, `SIM 1 · <carrier>`, `SIM 2 · <carrier>`) so AI calls dial immediately without stalling.
  - Automatically passes `TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE` when a preferred SIM is saved or when only one SIM is installed.
- **In-App Dial Pad & Recent Calls (`Call` Tab)**
  - Toggle the collapsible numeric **Dial pad** right beside **Contacts** (`0–9` with `ABC–WXYZ` sub-labels, `*`, `#`, hold `0` for `+`, backspace with long-press clear, and keyboard-tap haptics).
  - View the latest **5 Recent calls** directly below **AI receptionist** with resolved contact names, direction/`AI`/timestamp metadata (missed/declined in red), a plain **`AI call`** button (opens a quick goal dialog with presets), a one-tap **Call back** icon, tap-to-open transcript details, and **`See all`** linking to **Logs**.
- **In-App Voice Studio (`Studio` Tab — No SIM Needed)**
  - Dedicated Light/Dark-adaptive Voice Studio right inside the app to call and test your AI live over mic & speaker (or via silent typed messages) before dialing a real carrier number.
  - Switch between **Inbound** (tests `take_message`) and **Outbound** (tests `save_call_summary`) with quick scenario chips (*Pricing QA*, *Refund policy*, *Urgent msg*, *Hinglish QA*, *Book table*).
  - Minimal flat 9-bar waveform (`VoicePulseView`), dual **Mic input / AI voice** RMS level meters, live call timer, **Mic on/muted**, **Speaker**, **Record off/on** toggles, quick **Voice** chips, **Starting language** switcher, live chat transcript bubbles, and instant **AI message / call summary** readout.
- **On-Device SQLite History & Transcripts**
  - Stores calls, call state events, live/completed transcripts, and AI-captured messages/summaries locally in `callmind.db`.
  - Filter by **All**, **AI calls**, **Messages**, or **Recordings**, and open any call for full chat bubbles, urgency level, callback details, and event timeline.
- **Strict Language Lock & Anti-Repetition**
  - **16 language options** in **Config → Language**: *Auto-Detect (Locks After First Clear Sentence)*, Hindi (हिंदी), English (US / International), Maithili (मैथिली), Spanish (Español), French (Français), German (Deutsch), Japanese (日本語), Mandarin Chinese (中文), Arabic (العربية), Portuguese (Português), Russian (Русский), Italian (Italiano), Korean (한국어), Bengali (বাংলা), and Marathi (मराठी).
  - Stays locked in the selected language (or the caller's first clear full sentence in Auto-Detect) and switches **only** when the caller explicitly asks to change languages. Anti-repetition rules keep the AI from repeating stock phrases across turns, and polite Hindi/Hinglish hang-up phrases (e.g., `"काट दीजिए"`, `"रख दीजिए"`, `"बंद कर दीजिए"`, `"call cut kar do"`) are supported cleanly.
- **Zero-Latency Business Knowledge Base Grounding**
  - Upload business documents (`.pdf`, `.docx`, `.txt`, `.md`, `.csv`, `.json`) directly in **Config → Business Knowledge Base**.
  - On-device extraction & tokenization (`pdfbox-android` for PDFs, streaming XML/ZIP for `.docx`, structured parsing for `.csv`/`.json`) stores documents in SQLite and keeps the combined context pre-built in memory (`0 ms` DB/vector-search lookup latency).
  - Automatically injects grounded business memory straight into Gemini Live's `systemInstruction` for incoming calls, outbound calls, and Mic Test AI sessions so answers on pricing, policies, menus, and support stay accurate and grounded.
  - Manage per-document ON/OFF toggles, token budget meter (`60,000` token cap), extracted text preview, and deletion directly inside **Config**.
- **Call Recording & Built-in Player**
  - **ON/OFF toggle in Config (`Call Recording`):** Enable or disable two-way recording (`caller + AI`) for outgoing AI calls, incoming AI calls, and Mic Test AI sessions. Off by default.
  - Saves sample-accurate mixed 16 kHz mono WAV files locally under `filesDir/recordings/` (with barge-in alignment and saturating Int16 clamping).
  - **Playback section (`Logs → Recordings` & Call Details):** Inline play/pause, seek bar, live timer, file size, transcript link, and delete recording control.
- **Flat Light & Dark Design System with Instant Theme Picker**
  - Clean, gradient-free, shadow-free native Android UI built on a `4/8dp` spacing grid (`res/values/dimens.xml`), one outlined `24dp` vector icon set, custom pill switches, tonal chips/buttons, edge-to-edge system bars, and a single accent color (`#7E22CE` light / `#D8B4FE` dark; green for **Answer**, red for **End call** / **Decline** / **Spam**).
  - Switch instantaneously between **`System`**, **`Light`**, and **`Dark`** in **Config → Appearance** (`ThemeHelper.kt` uses in-process `applyOverrideConfiguration` + zero-animation `recreate()` and clears any legacy `UiModeManager` override once — no black-screen delay).
  - Docked 5-tab bottom navigation (`Call` · `Sales` · `Studio` · `Logs` · `Config`) with a centered pill indicator behind the active icon and automatic hide when the keyboard opens.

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
            MAIN["MainActivity - Call, Sales, Studio, Logs, Config"]
            SALESTAB["SalesTabController - Lead Queue and Scheme Docs"]
            CONTACTS["ContactsActivity - All, Starred, History, Manual Spam"]
            INCALL["InCallActivity - Light/Dark, SIM Picker, Live Wave"]
            DETAIL["CallDetailActivity - WAV Player and Events"]
            NOTIF["CallNotificationManager - CallStyle and Missed Calls"]
            ACTION["CallNotificationActionReceiver - Decline, Hang up, Call back"]
            SPLASH["GoCallSplashView - 4s Animated Logo"]
        end

        subgraph TCTRL["Telecom Control Layer"]
            INCALLSVC["CallMindInCallService - Default Dialer"]
            REG["CallRegistry - Live Selector and onCallRemoved Lookup"]
            CMD["CallCommandController - Dial, Answer, Hold, DTMF"]
            HIDDEN["HiddenApiBypass - enter/exitBackgroundAudioProcessing"]
        end

        subgraph BACKEND["Embedded Backend - LocalBackendService"]
            ORCH["CallMindBackend - Foreground Service Orchestrator"]
            SALES["SalesQueueManager and LeadImporter - CSV, TXT, VCF"]
            DB[("SQLite callmind.db v4 - Calls, Events, Transcripts, Docs, Leads")]
            KB["KnowledgeExtractor - PDF, DOCX, TXT, MD, CSV, JSON in RAM"]
            REC["CallRecorder - Two-Way 16 kHz Mono WAV Mixer"]
            PIPE["MediaPipeProvider - Binder Socketpair FD"]
            FRAMING["LocalMediaChannel - Binary Frame Codec"]
            WS["EmbeddedHttpServer - Loopback WS Fallback 127.0.0.1:47822"]
            STORE["SettingsStore and KeystoreCrypto - AES-256-GCM"]
            SEC["AppSecurity - Integrity, Cert Pin, Anti-Debug and Hook Check"]
        end

        subgraph AGENT["AI Voice Pipeline"]
            PROMPT["PromptBuilder - Multilingual, Sales and Grounded Context"]
            GEMINI["GeminiLiveCallAgent - Tools, Barge-In, Hangup Guard"]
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
    MAIN --> SALESTAB
    SALESTAB --> SALES
    SALES --> ORCH
    ORCH -->|"onSalesCallFinished"| SALES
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
    RESAMP -->|"20 ms PCM frames"| FRAMING
    RESAMP -->|"Fallback"| WS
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
    ENGINE <-->|"open_media_channel (Binder FD)"| PIPE
    PIPE <-->|"Full-duplex socketpair"| FRAMING
    FRAMING <-->|"20 ms PCM frames"| ORCH
    ENGINE -.->|"WS fallback 127.0.0.1:47822"| WS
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
    class MAIN,SALESTAB,CONTACTS,INCALL,DETAIL,NOTIF,ACTION,SPLASH uiNode
    class INCALLSVC,REG,CMD,HIDDEN tctrlNode
    class ORCH,SALES,DB,KB,REC,PIPE,FRAMING,WS backendNode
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
    Shell->>Backend: open_media_channel via MediaPipeProvider (Binder socketpair FD)
    Note over Backend,Shell: Zero TCP/IP packets - falls back to WS 127.0.0.1:47822 only if unavailable
    Gemini-->>Backend: setupComplete
    loop Every 20 ms - 16 kHz mono s16le PCM
        Caller->>Shell: Voice captured from VOICE_DOWNLINK
        Shell->>Backend: Forward 640-byte PCM frame (binder_fd)
        Backend->>Gemini: Stream caller audio and record WAV
        Gemini-->>Backend: AI speech 24 kHz PCM
        Backend->>Shell: Resampled 16 kHz PCM (binder_fd) and record WAV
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
- A detached shell-UID worker process (`callmind_shell`, launched on-device via Wireless debugging with `nohup setsid` and tracked safely via `pidof` — no PC or root needed) captures `VOICE_DOWNLINK` (caller audio) and injects AI speech into `AudioDeviceInfo.TYPE_TELEPHONY` (call uplink) as 16 kHz mono 16-bit PCM frames over a **Binder-delivered Unix socketpair FD** (`MediaPipeProvider` + `LocalMediaChannel`), falling back to loopback WebSocket (`127.0.0.1:47822`) only if the pipe is unavailable.
- Local ADB discovery uses `connectTls()` with a direct `NsdManager` TLS fallback (`_adb-tls-connect._tcp`) and disconnects temporary ADB sockets before/after launch so stale TLS connections never stall `adbd` on Android 15 OEM builds.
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
1. **Bootstrap (`ShellLauncher.kt` / `CallAudioBridge.kt`):** After pairing, GoCall.AI clears any stale ADB socket, connects to its own `adbd` over `127.0.0.1`, cleans up any stale `callmind_shell` process safely via `pidof` (avoiding `pkill -f` self-kill issues on Android 14+), and launches `ShellServerMain` via `app_process` + `nohup setsid` running under **`uid=2000` (`shell`)**. `grantSelfPermissions()` runs best-effort *after* `callmind_shell` is live so a slow OEM `pm grant` never delays startup, and `CallAudioBridge` splits lifecycle (`callaudio-lifecycle`) from call commands (`callaudio-cmd`) with a direct `isRunning()` fast path. Audio engine logs (transport choice, errors, and live `captureLoop` peak amplitudes) go directly to `/data/local/tmp/callmind_shell.log`.
2. **Authenticated Control Channel (`127.0.0.1:47821`):** `ShellServerMain` binds strictly to loopback (`SO_REUSEADDR`, `tcpNoDelay = true`) and accepts newline-delimited JSON commands (`ping`, `start`, `stop`, `exit`) protected by a random per-install token. `ShellClient` exposes explicit error diagnostics (`lastError`) and retries `start` once with a `10s` read timeout.
3. **Silent Call Audio Bridge (`CallAudioEngine.kt`):** When an AI call becomes active, `CallMindInCallService` calls `enterBackgroundAudioProcessing()` so the handset speaker/mic stay quiet, and tells `callmind_shell` to open:
   - `AudioRecord` on **`VOICE_DOWNLINK`** (`16 kHz` mono PCM) to read the remote caller's voice.
   - `AudioTrack` routed to **`AudioDeviceInfo.TYPE_TELEPHONY`** to inject the AI's voice directly into the call uplink.
4. **Binder Socketpair Media Pipe (`MediaPipeProvider.kt` + `LocalMediaChannel.kt`):** `callmind_shell` calls `open_media_channel` on `content://com.callmind.ai.mediapipe` via `IActivityManager.getContentProviderExternal()`. `MediaPipeProvider` creates a full-duplex kernel Unix socketpair (`ParcelFileDescriptor.createSocketPair()`) and hands one end to `callmind_shell` over Binder. Both sides exchange length-prefixed binary frames (`TYPE_CALLER_PCM = 1`, `TYPE_AGENT_PCM = 2`, `TYPE_CONTROL_JSON = 3`) with **zero TCP/IP packets** and **no `LocalSocket connect`**. A token-authenticated loopback WebSocket (`ws://127.0.0.1:47822/v1/device-media`, `tcpNoDelay = true`, clean close teardown) stays as fallback only.
   - **Why not TCP loopback or abstract `LocalSocket`?** On **iQOO Z7 5G / Android 15 (Funtouch OS 15)**, `persist.sys.vivofirewall=1` severely throttled `127.0.0.1` packets from `uid=2000` to the app (`rto: 26 s`, `cwnd: 1`, >1 MB stuck in the send buffer, triggering Gemini `1008` inactivity closes even though `VOICE_DOWNLINK` captured loud speech at `maxAmp=20761`). Meanwhile, Android SELinux blocks `u:r:shell:s0` from calling `connect()` on an `u:r:untrusted_app:s0` abstract `LocalSocket` (`Permission denied`). Passing an already-connected socketpair FD over Binder avoids both completely.
5. **Security & Isolation:** `MediaPipeProvider` is protected by `android.permission.DUMP` (signature|privileged, held by `shell`), enforces `Binder.getCallingUid() == Process.SHELL_UID`, verifies the `callId` is an active AI call, and performs a constant-time `MessageDigest.isEqual` check against the app's random `internalToken`. Both internal ports (`47821` and fallback `47822`) listen **only on `127.0.0.1`**. Regular **manual calls** never enter background audio processing and never touch `callmind_shell`.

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

> **Compatibility note:** Because this relies on standard Android `shell` privileges plus OEM audio HAL support for `VOICE_DOWNLINK` / `TYPE_TELEPHONY`, behavior can vary by manufacturer and Android version. End-to-end two-way AI call audio is verified on **Redmi Note 12 5G (`22111317I`, Android 14)** and **iQOO Z7 5G (`I2223`, Android 15 / Funtouch OS 15)**.

### Call Latency & Real-Time Pipeline

GoCall.AI is architected to eliminate extra server hops and lookup stalls on every turn:

| Stage | Behavior / Value | Source |
|---|---|---|
| **Call-audio framing & IPC** | `20 ms` frames (`16 kHz` mono s16le PCM, `320` samples / `640` bytes) over Binder Unix socketpair FD (`binder_fd`, primary) or `ws://127.0.0.1:47822` (fallback) | `LocalMediaChannel.kt`, `MediaPipeProvider.kt`, `MediaStream.kt` |
| **Knowledge base grounding** | **`0 ms` per-turn lookup** — documents are pre-extracted, tokenized, kept in memory, and injected once into `setup.systemInstruction` (no vector DB or RAG query during calls) | `CallMindBackend.kt`, `KnowledgeExtractor.kt` |
| **AI transport** | Direct on-device WebSocket (`WSS`) to Gemini Live `BidiGenerateContent` with no intermediate cloud backend or tunnel | `GeminiLiveCallAgent.kt` |
| **Audio resampling** | Streaming linear `24 kHz → 16 kHz` PCM resampler producing `20 ms` output frames continuously | `PcmResampler.kt` |
| **Barge-in interruption** | Immediate playback queue flush (`{"type":"clear"}` + `clearPlayback()`) on Gemini `interrupted` event | `GeminiLiveCallAgent.kt`, `LocalMicAudioIo.kt` |
| **Greeting trigger delay** | `50 ms` (incoming / Voice Studio) · `300 ms` (outbound) after both `setupComplete` and audio path are live | `GeminiLiveCallAgent.kt` |

> **What affects real-world response time:** End-to-end spoken turnaround is not fixed inside the app—it depends mainly on your mobile data / Wi-Fi round-trip to Gemini Live, the selected model's voice activity detection (VAD) & generation speed, and your phone's carrier audio HAL buffering. No synthetic benchmark numbers are claimed here; use the **`Studio`** tab to feel actual live latency on your network before placing a SIM call.

---

## Screens & Controls

1. **Call Tab (Home)**
   - **Compact brand header & setup status:** Small `32dp` GoCall.AI logo mark beside the wordmark with plain `AI ready` / `Add API key` status. Once all 4 setup items pass, the 3-column summary collapses into a single quiet hairline row (`Dialer, audio, and AI ready   Setup >`).
   - **New call composer & Dial pad:** Phone field with a collapsible **Dial pad** button (`0–9` with letters, hold `0` for `+`, backspace/clear, haptics) and **`Contacts`** button, **Call goal** box + tonal presets, primary **`AI call`**, tonal **`Call`**, and outlined **`Test call`**.
   - **AI receptionist row:** Ripple-backed row with a custom pill switch (`Answers after 1 second · Kore voice` when enabled).
   - **Recent calls:** Latest 5 non-test calls directly below **AI receptionist**, with contact-name lookup, missed/declined highlight, plain **`AI call`** button (goal dialog), one-tap **Call back** icon, tap-to-open details, and **`See all`** linking to **Logs**.
2. **Sales Tab (`SalesTabController`)**
   - Upload campaign scheme documents, optionally include the global Knowledge Base, customize the pitch goal and delay (`5–120s`), and keep **Skip Spam** enabled.
   - Import opted-in phone numbers via paste or `.csv` / `.txt` / `.vcf` file picker with automatic deduplication and spam flagging.
   - Control the sequential dialer with **Start / Pause / Resume / Skip / Call now / Stop / Retry failed / Clear**, and review per-lead statuses and summaries live.
3. **Contacts, Call history & Spam (`ContactsActivity`)**
   - Filter between **`All`**, **`Starred`**, **`Call history`** (merges Android's `READ_CALL_LOG` with GoCall.AI's SQLite calls), and **`Spam`** (live count + **`Add`** manual number entry — 100% local via `SpamClassifier.kt`, zero automatic classification).
   - Flat hairline-separated rows with `48dp` **`AI call`** (inline goal dialog + presets), tonal **`Call`**, and **`Mark spam` / `Not spam`** buttons.
   - Search instantaneously by name or phone digits, or tap any row to select it straight into the dialer composer.
4. **Studio Tab (In-App Voice Studio)**
   - Flat Light/Dark-adaptive testing stage with a 9-bar `VoicePulseView` waveform, dual **Mic input / AI voice** RMS level meters, call timer, and `48dp` **Mic on/muted**, **Speaker**, and **Record off/on** toggles.
   - Simulate **Inbound** or **Outbound**, switch **Voice** and **Starting language** inline, inspect live transcript bubbles & saved tool output (`take_message` / `save_call_summary`), or send silent typed test turns.
5. **In-Call Screen (`InCallActivity`)**
   - Follows **Light/Dark mode** with resolved **contact name** + phone number, `tnum` call timer, subtle 9-bar `VoicePulseView` waveform, clear **Listening / Speaking / Connecting / Reconnecting / Preparing AI** states, and live scrolling transcript bubbles.
   - **Dual-SIM picker:** Appears automatically when Telecom requires SIM selection, with **Remember as default SIM**.
   - Incoming ringing actions: purple **`AI answer`**, red **`Decline`**, green **`Answer`**.
   - Active call actions: **`Hand to AI` / `Take over`**, **`Hold` / `Resume`**, tactile **`Keypad`**, and prominent `56dp` red **`End call`**.
6. **Logs Tab & Call Details (`CallDetailActivity`)**
   - Filter between **`All`**, **`AI calls`**, **`Messages`**, and **`Recordings`**.
   - Open hairline-separated sections with inline WAV audio player (Play/Pause, seek bar, live timer, file size, delete), saved AI outcomes/messages, full transcript bubbles, and event timeline.
7. **Config Tab (Settings)**
   - **Appearance:** Instant **`System`** / **`Light`** / **`Dark`** segmented picker right at the top (no black-screen relaunch, persists across restarts).
   - **AI engine:** Gemini API key with **Show / Hide API key** eye toggle (`ic_eye` / `ic_eye_off`), model (`gemini-3.8-live`, `gemini-live-1`, `gemini-2.5-flash-native-audio-preview-09-2025`, or custom), voice (`Kore`, `Puck`, `Charon`, `Fenrir`, `Aoede`), max call minutes (`1–30`).
   - **Receptionist and SIM:** Auto-answer toggle, answer delay (`0–15s`), your name, notes for callers, optional outbound greeting, and **Calling SIM** selector.
   - **Language:** 16 starting language options (default `Auto-detect`) with real-time dynamic code-switching (including Hinglish).
   - **Call recording:** Two-way WAV recording toggle, live count & disk usage, and **Open recordings** shortcut.
   - **Knowledge base:** Upload `.pdf`, `.docx`, `.txt`, `.md`, `.csv`, or `.json` files straight into zero-latency in-memory ground context (`60,000`-token budget bar, per-doc enable/pause switch, preview, and delete).
   - **App & updates:** Displays installed version/build, checks the HTTPS `version.json` feed automatically every 6 hours (or manually via **Check for updates**), downloads and verifies newer APKs against SHA-256 + pinned signing certificate, and launches Android's package installer. Supports remote announcements, model preset updates, `salesEnabled` flag, maintenance kill switch, and force-update gates.
   - **Call-audio helper recovery:** One-tap **Restart audio helper** button right above **Save**. No external HTTP/REST server or port `8787` is opened on the phone.

---

## Requirements & First-Time Setup

### Requirements
- **Android 10+** (`minSdk = 29`, `targetSdk = 35`) with an active SIM card
- **Gemini API key** from Google AI Studio (`aistudio.google.com`)
- **Wi-Fi connection (once per reboot)** for Android's built-in Wireless debugging bootstrap (mobile data works afterwards until reboot)

### Setup Steps on the Phone
1. Install the signed [gocall-1.0.0.apk](https://pub-e3ff3e23e43e47858ba1879a2c13f95e.r2.dev/gocall-1.0.0.apk) (or a locally built `app-debug.apk`).
2. Open **GoCall.AI** and complete the 4 setup items on the **Call** tab:
   - **1. Default phone app:** Tap **Set** and select **GoCall.AI**.
   - **2. Call audio helper:** While on Wi-Fi, tap **Set up**, enable **Developer options → Wireless debugging**, tap **Pair device with pairing code**, and enter the 6-digit code in the notification reply.
   - **3. Gemini Live API key:** Open **Config**, paste your Gemini API key, configure your name/voice/model (and preferred SIM on dual-SIM phones), and tap **Save Settings**.
   - **4. Background running:** Tap **Allow** to exempt the app from battery sleep so background auto-answer stays active.
3. *(Xiaomi / MIUI / HyperOS devices)*:
   - To install via `adb install`, enable **Developer options → Install via USB** (keep the phone unlocked to accept the confirmation popup), or copy the APK and install it from File Manager.
   - Enable **Developer options → USB debugging (Security settings)** or grant `WRITE_SECURE_SETTINGS` once via ADB (`adb shell pm grant com.callmind.ai android.permission.WRITE_SECURE_SETTINGS`) so the app can re-enable Wireless debugging automatically when needed.
   - In App Info → **Battery saver**, select **No restrictions** and turn **ON**: **Autostart**, **Other permissions → Show on Lock screen**, **Other permissions → Display pop-up windows while running in the background**, and **Full-screen notifications / Incoming calls** so background and locked-screen incoming AI calls run immediately without waiting to open the app.

---

## Troubleshooting

- **Call stays on "Calling..." and the other phone never rings (Dual-SIM):**
  - Phones with two SIMs and no OS default calling SIM wait in `STATE_SELECT_PHONE_ACCOUNT`. Select **SIM 1** or **SIM 2** in the in-call picker (enable **Remember as default SIM**), or set **Calling SIM (Dual-SIM)** in **Config**.
- **Call audio helper shows `Stopped` or fails to start:**
  - Tap **Start** to see the exact reason dialog. Ensure **Wireless debugging** is turned ON in Developer options and the phone is connected to Wi-Fi.
  - On **iQOO / Vivo (Funtouch OS 15)**, tap the **Wireless debugging** *label text* (not only its toggle) to open the sub-screen containing **Pair device with pairing code**.
  - If you reinstalled the app cleanly or revoked debugging keys, tap **Re-pair** in the dialog and pair once again with a 6-digit code.
  - Over USB/ADB, inspect startup/transport/amplitude logs in `/data/local/tmp/callmind_shell.log` (look for `opened Binder socketpair pipe`, `transport=binder_fd`, and `captureLoop ... maxAmp=...`), `call_events` (`audio.pipe_attached`, `audio.rx_stats`, `audio.pipe_closed`), and `adb logcat -s ShellLauncher CallMindShell CallAudioBridge`.
- **AI greets once and never replies to the caller:**
  - Check `/data/local/tmp/callmind_shell.log` and `call_events`: confirm `transport=binder_fd` (not `transport=ws`, which OEM firewalls like Vivo `vivofirewall` can throttle on loopback) and confirm non-zero `maxAmp` values on both `captureLoop` and `audio.rx_stats`.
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
│   ├── GeminiLiveCallAgent.kt       # Gemini Live WSS, tools, transcripts, barge-in & caller-consent hang-up guard
│   ├── GeminiLiveProtocol.kt        # BidiGenerateContent JSON builders
│   ├── LocalMicAudioIo.kt           # Mic/speaker audio loop for No-SIM Test AI mode
│   └── PcmResampler.kt              # Streaming linear 24 kHz <-> 16 kHz mono PCM resampler
├── audio/
│   ├── CallAudioBridge.kt           # App-to-shell audio lifecycle (split workers, fast-path ping & retry)
│   ├── CallAudioEngine.kt           # Shell-UID VOICE_DOWNLINK + TYPE_TELEPHONY audio loop (binder_fd + WS fallback)
│   ├── CallRecorder.kt              # Two-way 16 kHz mono WAV call recorder & mixer
│   ├── LocalMediaChannel.kt         # Framed binary IPC codec for ParcelFileDescriptor socketpair / LocalSocket
│   ├── MediaPipeProvider.kt         # DUMP-protected ContentProvider handing out socketpair FDs over Binder
│   └── MediaStream.kt               # PCM frame constants & control messages
├── backend/
│   ├── CallDatabase.kt              # Embedded SQLite v4 (calls, events, transcripts, messages, knowledge_docs, sales_leads, sales_scheme_docs)
│   ├── CallMindBackend.kt           # In-process orchestrator, RAM ground-memory, Sales hooks & deduplicated cleanup
│   ├── EmbeddedHttpServer.kt        # Loopback-only HTTP/1.1 + WebSocket server (127.0.0.1:47822 media stream)
│   ├── EmbeddedWebSocket.kt         # RFC 6455 frame encoder/decoder
│   ├── KnowledgeExtractor.kt        # On-device .pdf/.docx/.txt/.md/.csv/.json text extractor & tokenizer
│   ├── LocalBackendService.kt       # Foreground service keeping backend active
│   ├── Models.kt                    # Data models & defaults (incl. KnowledgeDoc & recording fields)
│   ├── PromptBuilder.kt             # Inbound, outbound & sales AI system prompts with grounded knowledge block
│   └── SettingsStore.kt             # Keystore-backed SharedPreferences persistence
├── sales/
│   ├── LeadImporter.kt              # Text, .csv, .txt & .vcf parser with last-10-digit dedupe & spam flags
│   ├── SalesModels.kt               # SalesLead & SalesQueueSnapshot models
│   └── SalesQueueManager.kt         # Sequential outbound sales dialer queue with delay, skip-spam & opt-out outcomes
├── security/
│   ├── AppSecurity.kt               # Runtime integrity, v2/v3 cert-pin, debugger & hook checks
│   ├── KeystoreCrypto.kt            # Fail-closed Keystore AES-256-GCM (enc:v2 AAD-bound) encryption
│   └── NativeVault.kt               # JNI bridge to stripped C string vault & anti-rebrand guard (libgcsec.so)
├── shell/
│   ├── BootReceiver.kt              # Restarts service & audio helper after boot/update
│   ├── CallMindAdbManager.kt        # Keystore-encrypted RSA keypair manager (0600) for local ADB
│   ├── PairingService.kt            # In-notification Wireless debugging pairing flow
│   ├── ShellClient.kt               # Loopback control client (127.0.0.1:47821, encrypted token)
│   ├── ShellLauncher.kt             # pidof/setsid shell launcher + stdin token-file handoff + NSD TLS
│   ├── ShellRuntime.kt              # Shell attribution context for app_process
│   └── ShellServerMain.kt           # Entry point for callmind_shell (MessageDigest.isEqual, fixed pool)
├── telecom/
│   ├── CallCommandController.kt     # TelecomManager, Dual-SIM & audio-processing control
│   ├── CallMindInCallService.kt     # Default-dialer InCallService + CallStyle notification lifecycle
│   ├── CallNotificationActionReceiver.kt # Background Decline / Hang up / Call back actions
│   ├── CallNotificationManager.kt   # CallStyle + fullScreenIntent + Missed call alerts
│   ├── CallRegistry.kt              # Active/pending call registry (retains idsByCall until onCallRemoved)
│   ├── CallStateMapper.kt           # Telecom state mapping
│   ├── PhoneContacts.kt             # On-device contacts & merged call history reader
│   └── SpamClassifier.kt            # Local manual spam list (Mark spam / Not spam)
└── ui/
    ├── CallAudioPlayer.kt           # Single-instance WAV playback controller
    ├── CallDetailActivity.kt        # Flat recording player, outcome, transcript & events
    ├── ContactsActivity.kt          # All / Starred / Call history / Spam browser
    ├── GoCallSplashView.kt          # 4-second native 60/120 FPS GoCall logo launch animation
    ├── InCallActivity.kt            # Light/Dark live calling UI, waveform, SIM picker & transcript
    ├── MainActivity.kt              # Call, Sales, Studio, Logs, and Config tabs (+ Show/Hide API key toggle & updater UI)
    ├── SalesTabController.kt        # Sales campaign UI, doc/lead pickers, queue controls & lead list
    ├── ThemeHelper.kt               # Instant in-process System / Light / Dark override
    ├── TranscriptRenderer.kt        # Chat bubble transcript renderer (light & dark)
    └── VoicePulseView.kt            # Flat 9-bar audio-reactive waveform view
├── update/
│   ├── RemoteConfigManager.kt       # BYOK-safe HTTPS remote config, kill switch, force update & SHA-256/cert APK verifier
│   └── UpdateApkProvider.kt         # Zero-AndroidX read-only ContentProvider for PackageInstaller
app/src/main/cpp/
├── CMakeLists.txt                   # Pure C11 build (-fvisibility=hidden, --strip-all, 16 KB page aligned)
├── gcsec.c                          # JNI_OnLoad + RegisterNatives, embedded SHA-256, anti-rebrand & /proc checks
└── gcsec_strings.h                  # Rolling-key encrypted vault (29 entries)
remote-config/
└── version.json.example             # Sample remote config & update feed manifest for Cloudflare R2 / static HTTPS hosts
```

### Exported Loading Animation Assets (`assets/loading-animation/`)
- `gocall_loading_1080p_60fps.mp4` — `1920×1080`, `60 FPS`, `4.000s`, H.264 on pure `#FFFFFF` white
- `gocall_loading_transparent.webm` — `1920×1080`, `60 FPS`, VP9 with real alpha transparency (`alpha_mode=1`)
- `gocall_loading_preview.gif` — `720×405`, `30 FPS`, looping preview GIF
- `gocall_loading_lottie.json` — Lottie v5.7.4 JSON embedding lossless RGBA PNG logo layers

---

## Security & Anti-Reverse-Engineering Hardening

No client-side Android APK can be made mathematically impossible to inspect on a rooted device, so GoCall.AI uses layered defense-in-depth to sharply raise the cost of decompilation, tampering, repackaging, and data extraction:

- **R8 Full Mode, Dictionary Obfuscation & Release Log Stripping:** `android.enableR8.fullMode=true` (`gradle.properties`), `isMinifyEnabled = true`, `isShrinkResources = true`, `-repackageclasses 'g'`, confusing ASCII identifier dictionary (`app/proguard-dict.txt`), `-overloadaggressively`, and renamed source attributes (`app/proguard-rules.pro`). Redundant wildcard keeps are removed, keeping only `ShellServerMain.main`, `NativeVault.b`/`v`, XML-inflated view constructors, and dynamically loaded BouncyCastle classes. Strips `Log.v/d/i/w/e/println` from release APKs and disables `callmind_shell` stdout/file logs in release.
- **Native C String Vault & Anti-Rebrand Guard (`libgcsec.so`):** Pure C11 library (`arm64-v8a` & `armeabi-v7a`, `-O2 -fvisibility=hidden -Wl,--strip-all -Wl,-z,max-page-size=16384` for 16 KB page-size alignment) bound dynamically via `JNI_OnLoad` + `RegisterNatives` (no exported `Java_*` symbols). Stores 29 rolling-key encrypted entries (Gemini WS endpoint, hidden Telecom reflection names, IPC/package/label/hook markers, and core `PromptBuilder` templates), decoded on demand with `__attribute__((noinline))` + `volatile` guards and wiped immediately — verified **0 plaintext hits** across `classes.dex` and both `libgcsec.so` ABIs. Multi-point native checks (`AppSecurity`, `CallCommandController`, `GeminiLiveCallAgent`, `MediaPipeProvider`) verify `packageName`, `app_name`, `!FLAG_DEBUGGABLE`, `/proc/self/status` `TracerPid`, `/proc/self/maps` hook markers, and APK v3 signing cert SHA-256 via embedded C SHA-256.
- **Fail-Closed Android Keystore AES-256-GCM (`enc:v2:`):** `KeystoreCrypto.kt` binds ciphertexts to each storage slot using AAD (`enc:v2:<iv>:<ct>`, seamlessly migrating legacy `enc:v1:` and plaintext entries) and fails closed on Keystore errors instead of falling back to plaintext. Encrypts `gemini_api_key`, `internal_token`, the `shell_server` control token (`ShellClient.kt`), and the RSA-2048 ADB private key (`filesDir/adb/adbkey.pk8`, mode `0600`).
- **Secret Redaction, Stdin Token Handoff & `FLAG_SECURE`:** `GeminiLiveProtocol.redactSecrets()` masks `?key=`, `&token=`, and `Bearer` values before logging or persisting `call_events`. `ShellLauncher` streams the control token over ADB stdin into a `0600` temp file that `ShellServerMain` reads and deletes immediately (keeping it out of `argv` / `/proc/<pid>/cmdline`). `MainActivity` enables `FLAG_SECURE` whenever the API key eye toggle reveals the key and automatically re-masks it in `onPause()`.
- **Loopback IPC, Prompt & Upload Hygiene:** `EmbeddedHttpServer` validates `X-Device-Token` with constant-time `MessageDigest.isEqual` *before* replying `HTTP/1.1 101` (no `?token=` query fallback), omits wildcard CORS headers, rejects negative `Content-Length`, and bounds worker pools (`ShellServerMain` too). `SalesTabController` uses capped stream reads (`readUriCapped`), `CallMindBackend` cleans orphaned `.mix`/`.wav.tmp` files on startup, `MainActivity` sanitizes `ACTION_DIAL` input, and `KnowledgeExtractor` neutralizes literal `<BUSINESS_KNOWLEDGE_BASE>` / `</BUSINESS_KNOWLEDGE_BASE>` tags.
- **Centralized Runtime Integrity & Anti-Tamper (`AppSecurity.kt`):** Enforced in `CallMindBackend.initialize()` (closing alternate entry-point bypasses) as well as `CallMindApplication` and `MainActivity`. Checks package name, active v2/v3 signing cert SHA-256 (`apkContentsSigners`), `FLAG_DEBUGGABLE`, attached debuggers, `/proc/self/status` `TracerPid`, and XOR-obfuscated instrumentation markers.
- **Network, Backup & Release Signing Hardening:** `network_security_config.xml` forces HTTPS/WSS globally and allows cleartext strictly on `127.0.0.1` / `localhost`. `allowBackup="false"`, `fullBackupContent="false"`, and `data_extraction_rules.xml` block cloud/USB extraction. Release builds fail fast unless signing env vars and `GOCALL_CERT_SHA256` are provided (pass `-PallowUnsignedRelease=true` only for local verification). Set `GOCALL_REMOTE_CONFIG_URL` to bake and lock the HTTPS update feed URL into release builds:

```powershell
$env:GOCALL_KEYSTORE_PATH = "C:\path\to\gocall-release.jks"
$env:GOCALL_KEYSTORE_PASSWORD = "..."
$env:GOCALL_KEY_ALIAS = "gocall"
$env:GOCALL_KEY_PASSWORD = "..."
$env:GOCALL_CERT_SHA256 = "YOUR_SIGNING_CERT_SHA256_HEX"
$env:GOCALL_REMOTE_CONFIG_URL = "https://your-host/version.json"
gradle assembleRelease
```

---

## Direct Updates & Remote Config (Cloudflare R2 / BYOK-Safe)

GoCall.AI stays 100% BYOK while supporting self-hosted APK updates and lightweight remote control via a single anonymous static HTTPS `version.json` file (no user data, API keys, or transcripts are ever sent; see `remote-config/version.json.example`):

- **Verified self-updater (`RemoteConfigManager.kt` + `UpdateApkProvider.kt`):** Checks `version.json` every 6 hours (or manually in **Config → App & updates**), enforces HTTPS-only (`followSslRedirects(false)`, `64 KB` JSON cap, `60 MB` APK cap), checks constant-time **SHA-256** (`MessageDigest.isEqual`), and verifies **package name**, **strictly newer `versionCode`**, and **pinned active signing cert SHA-256** via `PackageManager.getPackageArchiveInfo` before launching Android's installer (note: Android requires the user to tap **Update** once for sideloaded APKs).
- **Remote controls in `version.json`:** `enabled` / `disabledMessage` (maintenance kill switch), `minSupportedVersionCode` (non-cancelable force-update gate), `announcement` / `announcementId` (dismissible banner), `recommendedModel` / `presetModels` (regex-validated Gemini model list), and `salesEnabled` (feature flag).
- **Publishing a new release:** Increment `versionCode` & `versionName` in `app/build.gradle.kts`, rebuild signed with the **same** keystore, compute `(Get-FileHash app\build\outputs\apk\release\app-release.apk -Algorithm SHA256).Hash`, upload the APK and updated `version.json` (with `Cache-Control: no-cache, max-age=0`) to your R2 bucket.

> **Note:** Archive `app/build/outputs/mapping/release/mapping.txt` privately for every shipped release (never commit it or ship it in the APK) so you can retrace release crash logs. For multi-user commercial deployments using a shared developer key, move Gemini key custody and Play Integrity verdict verification to a backend server.

---

## Build & Test

Requires **JDK 17**, **Gradle 8.11+**, **Android SDK 35** (`build-tools 35.0.0`), **NDK `27.0.12077973`**, and **CMake `4.4.5`**.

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
- Unit tests (`app/src/test/kotlin/com/callmind/ai/CallMindCoreTest.kt`, **28 tests passing**): covers PCM resampling, Gemini Live setup payloads, prompt construction (including knowledge base grounding, language lock, anti-repetition & sales prompts), RFC 6455 WebSocket handshake/framing, call state mapping, two-way WAV recording & mix clamping, `.txt`/`.md`/`.csv`/`.json`/`.docx`/`.pdf` document extraction, RMS level metering, contacts/call-history merging & filtering, anti-tamper/integrity security checks, secret redaction & knowledge-tag neutralization, manual spam list filtering, incoming-call `CallStyle` notification selection, missed-call detection & non-overlapping notification IDs, live-call registry priority, transient network reconnect eligibility, lead import (text/`.csv`/`.vcf` deduplication & spam flagging), sales queue outcome mapping, the caller-consent AI hang-up guard (including polite Hindi/Hinglish phrases), and remote config / APK update verification (`remoteConfigValidatesUrlsHashesModelsAndApkMetadata`).

---

## Compatibility & Responsible Use

- **Device audio caveat:** Capturing `VOICE_DOWNLINK` and injecting audio into `TYPE_TELEPHONY` depends on Android OEM audio HAL behavior and shell-UID `CAPTURE_AUDIO_OUTPUT` privileges; some manufacturers or OS builds may restrict call-audio injection. Tested end-to-end on **Redmi Note 12 5G (Android 14)** and **iQOO Z7 5G (Android 15 / Funtouch OS 15)** via the Binder socketpair pipe. Use **Test AI on mic & speaker** first to verify Gemini Live connectivity, then test a call on your target device.
- **Responsible use:** Ensure you comply with local laws regarding automated phone calls, AI disclosure, DND/telemarketing consent rules (for the **Sales** queue, import only opted-in contacts you are permitted to call), and call recording/transcription consent.
