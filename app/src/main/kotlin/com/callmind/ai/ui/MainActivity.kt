package com.callmind.ai.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.role.RoleManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.callmind.ai.R
import com.callmind.ai.audio.CallAudioBridge
import com.callmind.ai.backend.AppSettings
import com.callmind.ai.backend.CallMindBackend
import com.callmind.ai.backend.CallRecord
import com.callmind.ai.backend.LocalBackendService
import com.callmind.ai.shell.PairingService
import com.callmind.ai.shell.ShellLauncher
import com.callmind.ai.telecom.CallRegistry
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class MainActivity : Activity(), CallMindBackend.StateListener, CallRegistry.Listener {
    private class Step(root: View, number: Int, title: String) {
        val badge: TextView = root.findViewById(R.id.stepNumber)
        val status: TextView = root.findViewById(R.id.stepStatus)
        val action: Button = root.findViewById(R.id.stepAction)

        init {
            badge.text = number.toString()
            root.findViewById<TextView>(R.id.stepTitle).text = title
        }

        fun render(done: Boolean, statusText: String, actionText: String?) {
            status.text = statusText
            badge.setBackgroundResource(if (done) R.drawable.step_badge_done else R.drawable.step_badge)
            badge.setTextColor(badge.context.getColor(if (done) R.color.on_ink else R.color.muted))
            action.visibility = if (actionText == null) View.GONE else View.VISIBLE
            if (actionText != null) action.text = actionText
        }
    }

    private enum class Tab { CALL, HISTORY, SETTINGS }
    private enum class HistoryFilter { ALL, AI, MESSAGES }

    private var currentTab = Tab.CALL
    private var historyFilter = HistoryFilter.ALL
    private var audioStatus: CallAudioBridge.Status? = null
    private var audioLaunchResult: ShellLauncher.Result? = null
    private var audioStarting = false
    private var setupExpandedOverride = false
    private var bindingSwitches = false
    private var selectedVoice = AppSettings.DEFAULT_VOICE
    private var selectedSimId = ""

    private lateinit var backendDot: View
    private lateinit var backendStatusText: TextView
    private lateinit var activeCallPill: Button

    private lateinit var tabCall: View
    private lateinit var tabHistory: View
    private lateinit var tabSettings: View
    private lateinit var navCall: TextView
    private lateinit var navHistory: TextView
    private lateinit var navSettings: TextView

    private lateinit var setupReadyBar: View
    private lateinit var setupPanel: View
    private lateinit var stepRole: Step
    private lateinit var stepAudio: Step
    private lateinit var stepGemini: Step
    private lateinit var stepBattery: Step

    private lateinit var numberInput: EditText
    private lateinit var callGoalInput: EditText
    private lateinit var goalPresetRow: LinearLayout
    private lateinit var autoAnswerSummary: TextView
    private lateinit var homeAutoAnswerSwitch: Switch

    private lateinit var filterAll: TextView
    private lateinit var filterAi: TextView
    private lateinit var filterMessages: TextView
    private lateinit var historyEmpty: TextView
    private lateinit var historyContainer: LinearLayout

    private lateinit var geminiKeyInput: EditText
    private lateinit var geminiModelInput: EditText
    private lateinit var modelPresetRow: LinearLayout
    private lateinit var voicePresetRow: LinearLayout
    private lateinit var maxDurationInput: EditText
    private lateinit var settingsAutoAnswerSwitch: Switch
    private lateinit var autoDelayInput: EditText
    private lateinit var ownerNameInput: EditText
    private lateinit var ownerAboutInput: EditText
    private lateinit var outboundIntroInput: EditText
    private lateinit var simPresetRow: LinearLayout
    private lateinit var restEndpointText: TextView
    private lateinit var restEnabledSwitch: Switch
    private lateinit var restLanSwitch: Switch
    private lateinit var restPortInput: EditText
    private lateinit var restApiKeyText: TextView

    private var pendingDial: Pair<String, Boolean>? = null
    private var pendingTestAi = false
    private var wifiDialog: AlertDialog? = null

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            runOnUiThread {
                wifiDialog?.dismiss()
                if (audioStatus == CallAudioBridge.Status.STOPPED) refreshAudioStatus()
                else renderSetup()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CallMindBackend.initialize(this)
        LocalBackendService.start(this)
        setContentView(R.layout.activity_main)
        bindViews()
        populateSettingsFields()
        applyDialIntent(intent)
        selectTab(Tab.CALL)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyDialIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        CallMindBackend.addListener(this)
        CallRegistry.addListener(this)
        renderHeader()
        renderSetup()
        renderAutoAnswerSummary()
        renderHistory()
        renderRestMeta()
        refreshAudioStatus()
        runCatching {
            getSystemService(ConnectivityManager::class.java).registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
                wifiCallback,
            )
        }
    }

    override fun onPause() {
        CallMindBackend.removeListener(this)
        CallRegistry.removeListener(this)
        runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(wifiCallback) }
        wifiDialog?.dismiss()
        super.onPause()
    }

    override fun onBackendStateChanged() {
        renderHeader()
        renderSetup()
        renderAutoAnswerSummary()
        renderRestMeta()
        if (currentTab == Tab.HISTORY) renderHistory()
    }

    override fun onCallsChanged() {
        runOnUiThread(::renderHeader)
    }

    private fun bindViews() {
        findViewById<View>(R.id.root).setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        backendDot = findViewById(R.id.backendDot)
        backendStatusText = findViewById(R.id.backendStatusText)
        activeCallPill = findViewById(R.id.activeCallPill)
        activeCallPill.setOnClickListener {
            startActivity(Intent(this, InCallActivity::class.java))
        }

        tabCall = findViewById(R.id.tabCall)
        tabHistory = findViewById(R.id.tabHistory)
        tabSettings = findViewById(R.id.tabSettings)
        navCall = findViewById(R.id.navCall)
        navHistory = findViewById(R.id.navHistory)
        navSettings = findViewById(R.id.navSettings)
        navCall.setOnClickListener { selectTab(Tab.CALL) }
        navHistory.setOnClickListener { selectTab(Tab.HISTORY) }
        navSettings.setOnClickListener { selectTab(Tab.SETTINGS) }

        setupReadyBar = findViewById(R.id.setupReadyBar)
        setupPanel = findViewById(R.id.setupPanel)
        findViewById<View>(R.id.toggleSetupText).setOnClickListener {
            setupExpandedOverride = !setupExpandedOverride
            renderSetup()
        }
        stepRole = Step(findViewById(R.id.stepRole), 1, "Default phone app")
        stepAudio = Step(findViewById(R.id.stepAudio), 2, "Call audio helper")
        stepGemini = Step(findViewById(R.id.stepGemini), 3, "Gemini Live API key")
        stepBattery = Step(findViewById(R.id.stepBattery), 4, "Background running")

        stepRole.action.setOnClickListener { requestDialerRole() }
        stepAudio.action.setOnClickListener {
            if (audioStatus == CallAudioBridge.Status.STOPPED) restartAudio() else startAudioSetup()
        }
        stepGemini.action.setOnClickListener { selectTab(Tab.SETTINGS) }
        stepBattery.action.setOnClickListener { requestBatteryExemption() }

        numberInput = findViewById(R.id.numberInput)
        callGoalInput = findViewById(R.id.callGoalInput)
        goalPresetRow = findViewById(R.id.goalPresetRow)
        buildGoalPresets()

        findViewById<Button>(R.id.aiCallButton).setOnClickListener {
            requestOrPlaceCall(numberInput.text.toString(), useAi = true)
        }
        findViewById<Button>(R.id.manualCallButton).setOnClickListener {
            requestOrPlaceCall(numberInput.text.toString(), useAi = false)
        }
        findViewById<Button>(R.id.testAiButton).setOnClickListener { requestOrStartTestAi() }

        autoAnswerSummary = findViewById(R.id.autoAnswerSummary)
        homeAutoAnswerSwitch = findViewById(R.id.homeAutoAnswerSwitch)
        homeAutoAnswerSwitch.setOnCheckedChangeListener { _, checked ->
            if (bindingSwitches) return@setOnCheckedChangeListener
            if (checked && !CallMindBackend.settings().geminiConfigured) {
                toast("Add your Gemini API key in Settings first")
                bindingSwitches = true
                homeAutoAnswerSwitch.isChecked = false
                bindingSwitches = false
                selectTab(Tab.SETTINGS)
                return@setOnCheckedChangeListener
            }
            CallMindBackend.setAutoAnswer(checked)
            LocalBackendService.start(this)
            syncSwitchStates(checked)
        }

        // History
        filterAll = findViewById(R.id.filterAll)
        filterAi = findViewById(R.id.filterAi)
        filterMessages = findViewById(R.id.filterMessages)
        historyEmpty = findViewById(R.id.historyEmpty)
        historyContainer = findViewById(R.id.historyContainer)
        filterAll.setOnClickListener { setHistoryFilter(HistoryFilter.ALL) }
        filterAi.setOnClickListener { setHistoryFilter(HistoryFilter.AI) }
        filterMessages.setOnClickListener { setHistoryFilter(HistoryFilter.MESSAGES) }

        // Settings
        geminiKeyInput = findViewById(R.id.geminiKeyInput)
        geminiModelInput = findViewById(R.id.geminiModelInput)
        modelPresetRow = findViewById(R.id.modelPresetRow)
        voicePresetRow = findViewById(R.id.voicePresetRow)
        maxDurationInput = findViewById(R.id.maxDurationInput)
        settingsAutoAnswerSwitch = findViewById(R.id.settingsAutoAnswerSwitch)
        autoDelayInput = findViewById(R.id.autoDelayInput)
        ownerNameInput = findViewById(R.id.ownerNameInput)
        ownerAboutInput = findViewById(R.id.ownerAboutInput)
        outboundIntroInput = findViewById(R.id.outboundIntroInput)
        simPresetRow = findViewById(R.id.simPresetRow)
        restEndpointText = findViewById(R.id.restEndpointText)
        restEnabledSwitch = findViewById(R.id.restEnabledSwitch)
        restLanSwitch = findViewById(R.id.restLanSwitch)
        restPortInput = findViewById(R.id.restPortInput)
        restApiKeyText = findViewById(R.id.restApiKeyText)

        settingsAutoAnswerSwitch.setOnCheckedChangeListener { _, checked ->
            if (bindingSwitches) return@setOnCheckedChangeListener
            syncSwitchStates(checked)
        }
        findViewById<Button>(R.id.copyApiKeyButton).setOnClickListener {
            val key = CallMindBackend.settings().restApiKey
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("CallMind API Key", key))
            toast("API key copied")
        }
        findViewById<Button>(R.id.rotateApiKeyButton).setOnClickListener {
            val next = CallMindBackend.regenerateApiKey()
            restApiKeyText.text = next
            toast("API key rotated")
        }
        findViewById<Button>(R.id.restartAudioButton).setOnClickListener { restartAudio() }
        findViewById<Button>(R.id.saveSettingsButton).setOnClickListener { saveSettingsFromUi() }
    }

    private fun buildGoalPresets() {
        val presets = listOf(
            "Book table" to "Ask to book a table for 2 tonight at 8 PM. Confirm the name and booking details.",
            "Order status" to "Ask for the current status and expected delivery time of my recent order.",
            "Reminder" to "Politely remind the person about our meeting tomorrow at 10 AM and ask if they can still make it.",
            "Callback" to "Let them know I missed them and ask when is a good time for me to call them back.",
        )
        goalPresetRow.removeAllViews()
        for ((label, text) in presets) {
            goalPresetRow.addView(
                makeChip(label, selected = false) {
                    callGoalInput.setText(text)
                },
            )
        }
    }

    private fun buildModelAndVoiceChips(currentModel: String) {
        modelPresetRow.removeAllViews()
        for (model in AppSettings.PRESET_MODELS) {
            modelPresetRow.addView(
                makeChip(model, selected = model == currentModel) {
                    geminiModelInput.setText(model)
                    buildModelAndVoiceChips(model)
                },
            )
        }
        voicePresetRow.removeAllViews()
        for (voice in AppSettings.PRESET_VOICES) {
            voicePresetRow.addView(
                makeChip(voice, selected = voice == selectedVoice) {
                    selectedVoice = voice
                    buildModelAndVoiceChips(geminiModelInput.text.toString().trim())
                },
            )
        }
    }

    private fun buildSimChips() {
        simPresetRow.removeAllViews()
        val sims = CallMindBackend.listSimOptions()
        simPresetRow.addView(
            makeChip("Ask every time", selected = selectedSimId.isBlank()) {
                selectedSimId = ""
                buildSimChips()
            },
        )
        for (sim in sims) {
            simPresetRow.addView(
                makeChip(sim.label, selected = sim.id == selectedSimId) {
                    selectedSimId = sim.id
                    buildSimChips()
                },
            )
        }
    }

    private fun makeChip(label: String, selected: Boolean, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = 12f
            setBackgroundResource(if (selected) R.drawable.bg_chip_selected else R.drawable.bg_chip)
            setTextColor(getColor(if (selected) R.color.on_ink else R.color.ink))
            setPadding(dp(12), dp(6), dp(12), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginEnd = dp(8)
            }
            setOnClickListener { onClick() }
        }

    private fun selectTab(tab: Tab) {
        currentTab = tab
        tabCall.visibility = if (tab == Tab.CALL) View.VISIBLE else View.GONE
        tabHistory.visibility = if (tab == Tab.HISTORY) View.VISIBLE else View.GONE
        tabSettings.visibility = if (tab == Tab.SETTINGS) View.VISIBLE else View.GONE

        navCall.setTextColor(getColor(if (tab == Tab.CALL) R.color.ink else R.color.muted))
        navHistory.setTextColor(getColor(if (tab == Tab.HISTORY) R.color.ink else R.color.muted))
        navSettings.setTextColor(getColor(if (tab == Tab.SETTINGS) R.color.ink else R.color.muted))

        if (tab == Tab.HISTORY) renderHistory()
        if (tab == Tab.SETTINGS) {
            populateSettingsFields()
            renderRestMeta()
        }
    }

    private fun populateSettingsFields() {
        val s = CallMindBackend.settings()
        selectedVoice = s.voice
        selectedSimId = s.preferredPhoneAccountId
        geminiKeyInput.setText(s.geminiApiKey)
        geminiModelInput.setText(s.geminiModel)
        maxDurationInput.setText(s.maxCallMinutes.toString())
        autoDelayInput.setText(s.autoAnswerDelaySec.toString())
        ownerNameInput.setText(s.ownerName)
        ownerAboutInput.setText(s.ownerAbout)
        outboundIntroInput.setText(s.outboundIntro)
        restEnabledSwitch.isChecked = s.restApiEnabled
        restLanSwitch.isChecked = s.restAllowLan
        restPortInput.setText(s.restPort.toString())
        restApiKeyText.text = s.restApiKey
        syncSwitchStates(s.autoAnswer)
        buildModelAndVoiceChips(s.geminiModel)
        buildSimChips()
    }

    private fun syncSwitchStates(autoAnswer: Boolean) {
        bindingSwitches = true
        homeAutoAnswerSwitch.isChecked = autoAnswer
        settingsAutoAnswerSwitch.isChecked = autoAnswer
        bindingSwitches = false
        renderAutoAnswerSummary()
    }

    private fun saveSettingsFromUi() {
        val cur = CallMindBackend.settings()
        val updated = cur.copy(
            geminiApiKey = geminiKeyInput.text.toString().trim(),
            geminiModel = geminiModelInput.text.toString().trim().ifBlank { AppSettings.DEFAULT_MODEL },
            voice = selectedVoice,
            maxCallMinutes = maxDurationInput.text.toString().toIntOrNull()?.coerceIn(1, 30) ?: 5,
            autoAnswer = settingsAutoAnswerSwitch.isChecked,
            autoAnswerDelaySec = autoDelayInput.text.toString().toIntOrNull()?.coerceIn(0, 15) ?: 1,
            ownerName = ownerNameInput.text.toString().trim().ifBlank { "Me" },
            ownerAbout = ownerAboutInput.text.toString().trim(),
            outboundIntro = outboundIntroInput.text.toString().trim(),
            restApiEnabled = restEnabledSwitch.isChecked,
            restAllowLan = restLanSwitch.isChecked,
            restPort = restPortInput.text.toString().toIntOrNull()?.coerceIn(1024, 65535) ?: AppSettings.DEFAULT_REST_PORT,
            preferredPhoneAccountId = selectedSimId,
        )
        CallMindBackend.saveSettings(updated)
        LocalBackendService.start(this)
        syncSwitchStates(updated.autoAnswer)
        renderRestMeta()
        renderSetup()
        renderHeader()
        toast("Settings saved")
    }

    // ---- Render helpers ----

    private fun renderHeader() {
        val cfg = CallMindBackend.settings()
        val hasLiveCall = CallRegistry.snapshot().isNotEmpty() || CallMindBackend.activeTestCallId() != null
        activeCallPill.visibility = if (hasLiveCall) View.VISIBLE else View.GONE

        val rest = CallMindBackend.restServerEndpoint()?.removePrefix("http://")
        val statusParts = buildList {
            add("Embedded backend live")
            if (rest != null) add(rest)
            add(if (cfg.geminiConfigured) "AI ready" else "Set API key")
        }
        backendStatusText.text = statusParts.joinToString(" · ")
        backendDot.backgroundTintList = ColorStateList.valueOf(
            getColor(if (cfg.geminiConfigured) R.color.live else R.color.ring),
        )
    }

    private fun renderAutoAnswerSummary() {
        val s = CallMindBackend.settings()
        autoAnswerSummary.text = when {
            !s.geminiConfigured -> "Add Gemini API key in Settings to enable."
            s.autoAnswer -> "ON · Answering after ${s.autoAnswerDelaySec}s using voice ${s.voice}."
            else -> "OFF · You can still tap \"Answer with AI\" on any call."
        }
    }

    private fun renderRestMeta() {
        val endpoint = CallMindBackend.restServerEndpoint()
        restEndpointText.text = if (endpoint != null) {
            "Listening at $endpoint (GET /health, /v1/calls, /v1/messages)"
        } else {
            "REST API server is stopped."
        }
    }

    private fun renderSetup() {
        val isDefault = getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_DIALER)
        val audioReady = audioStatus == CallAudioBridge.Status.READY
        val geminiReady = CallMindBackend.settings().geminiConfigured
        val batteryExempt = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

        stepRole.render(
            done = isDefault,
            statusText = if (isDefault) "Handling calls directly." else "Required for real SIM calls & AI answer.",
            actionText = if (isDefault) null else "Set",
        )
        val (aText, aAction) = when {
            audioStarting -> "Starting call-audio helper..." to "Start"
            audioStatus == null -> "Checking..." to null
            audioStatus == CallAudioBridge.Status.READY -> "Ready. AI talks silently on SIM calls." to null
            audioStatus == CallAudioBridge.Status.SETUP_REQUIRED -> "One-time Wireless debugging pairing (no PC)." to "Set up"
            else -> when (val res = audioLaunchResult) {
                ShellLauncher.Result.NeedsWifi -> "Stopped. Connect to Wi-Fi once to start it." to "Start"
                ShellLauncher.Result.WirelessDebuggingOff -> "Wireless debugging is off. Turn it on to start." to "Start"
                is ShellLauncher.Result.Failed -> "Start failed: ${res.reason}" to "Start"
                else -> "Paired, currently stopped." to "Start"
            }
        }
        stepAudio.render(audioReady, aText, aAction)
        stepAudio.action.isEnabled = !audioStarting
        stepGemini.render(
            done = geminiReady,
            statusText = if (geminiReady) "Configured (${CallMindBackend.settings().geminiModel})." else "Needed for Gemini Live voice calls.",
            actionText = if (geminiReady) null else "Add key",
        )
        stepBattery.render(
            done = batteryExempt,
            statusText = if (batteryExempt) "Exempt from battery sleep." else "Prevents OS from stopping auto-answer.",
            actionText = if (batteryExempt) null else "Allow",
        )

        val allDone = isDefault && audioReady && geminiReady && batteryExempt
        setupReadyBar.visibility = if (allDone) View.VISIBLE else View.GONE
        setupPanel.visibility = if (!allDone || setupExpandedOverride) View.VISIBLE else View.GONE
    }

    private fun setHistoryFilter(filter: HistoryFilter) {
        historyFilter = filter
        listOf(
            filterAll to (filter == HistoryFilter.ALL),
            filterAi to (filter == HistoryFilter.AI),
            filterMessages to (filter == HistoryFilter.MESSAGES),
        ).forEach { (view, selected) ->
            view.setBackgroundResource(if (selected) R.drawable.bg_chip_selected else R.drawable.bg_chip)
            view.setTextColor(getColor(if (selected) R.color.on_ink else R.color.ink))
        }
        renderHistory()
    }

    private fun renderHistory() {
        historyContainer.removeAllViews()
        if (historyFilter == HistoryFilter.MESSAGES) {
            val messages = CallMindBackend.listMessages(100)
            historyEmpty.visibility = if (messages.isEmpty()) View.VISIBLE else View.GONE
            historyEmpty.text = "No AI messages or call summaries yet."
            for (msg in messages) {
                val card = makeCard {
                    startActivity(
                        Intent(this, CallDetailActivity::class.java)
                            .putExtra(CallDetailActivity.EXTRA_CALL_ID, msg.callId),
                    )
                }
                val title = buildString {
                    append(if (msg.direction == "outgoing") "Summary · " else "Message · ")
                    append(msg.callerName?.takeIf { it.isNotBlank() } ?: msg.remoteNumber)
                }
                card.addView(textView(title, 14f, R.color.ink, bold = true))
                val body = msg.reason ?: msg.outcome ?: "No details"
                card.addView(textView(body, 13f, R.color.muted).apply { setPadding(0, dp(3), 0, 0) })
                val meta = buildString {
                    append(msg.urgency.uppercase())
                    append(" · ").append(formatTime(msg.takenAt))
                    if (!msg.callbackNumber.isNullOrBlank()) append(" · CB ").append(msg.callbackNumber)
                }
                card.addView(textView(meta, 11f, if (msg.urgency == "high") R.color.bad else R.color.muted).apply {
                    setPadding(0, dp(4), 0, 0)
                })
                historyContainer.addView(card)
            }
            return
        }

        val mode = if (historyFilter == HistoryFilter.AI) "ai" else null
        val calls = CallMindBackend.listCalls(100, mode)
        historyEmpty.visibility = if (calls.isEmpty()) View.VISIBLE else View.GONE
        historyEmpty.text = if (mode == "ai") "No AI calls yet." else "No calls recorded yet."
        for (call in calls) {
            historyContainer.addView(buildCallCard(call))
        }
    }

    private fun buildCallCard(call: CallRecord): View {
        val card = makeCard {
            startActivity(
                Intent(this, CallDetailActivity::class.java)
                    .putExtra(CallDetailActivity.EXTRA_CALL_ID, call.id),
            )
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(
            textView(call.remoteNumber, 15f, R.color.ink, bold = true).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        val badgeText = when {
            call.direction == "test" -> "TEST AI"
            call.mode == "ai" -> "AI"
            else -> "MANUAL"
        }
        val badge = textView(badgeText, 10f, if (call.mode == "ai") R.color.live else R.color.muted, bold = true).apply {
            setBackgroundResource(R.drawable.bg_chip)
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }
        top.addView(badge)
        card.addView(top)

        val meta = "${call.direction.replaceFirstChar { it.uppercase() }} · ${call.state} · ${formatTime(call.createdAt)}"
        card.addView(textView(meta, 12f, R.color.muted).apply { setPadding(0, dp(3), 0, 0) })
        call.summary?.takeIf { it.isNotBlank() }?.let { summary ->
            card.addView(textView(summary, 13f, R.color.ink).apply { setPadding(0, dp(5), 0, 0) })
        }
        return card
    }

    private fun makeCard(onClick: () -> Unit): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundResource(R.drawable.bg_panel)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(10) }
        setOnClickListener { onClick() }
    }

    private fun textView(value: String, sizeSp: Float, colorRes: Int, bold: Boolean = false): TextView =
        TextView(this).apply {
            text = value
            textSize = sizeSp
            setTextColor(getColor(colorRes))
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        }

    // ---- Actions ----

    private fun requestOrPlaceCall(rawNumber: String, useAi: Boolean) {
        val number = rawNumber.trim()
        if (number.isEmpty()) {
            numberInput.requestFocus()
            toast("Enter a phone number")
            return
        }
        if (useAi && !CallMindBackend.settings().geminiConfigured) {
            toast("Add your Gemini API key in Settings first")
            selectTab(Tab.SETTINGS)
            return
        }
        if (checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            pendingDial = number to useAi
            requestPermissions(arrayOf(Manifest.permission.CALL_PHONE), REQ_CALL_PHONE)
            return
        }
        val goal = if (useAi) callGoalInput.text.toString().trim().takeIf { it.isNotEmpty() } else null
        if (useAi && audioStatus != CallAudioBridge.Status.READY) {
            toast("Note: Call audio helper isn't ready yet. Set it up so AI can hear/speak on SIM calls.")
        }
        CallMindBackend.placeCall(number, useAi, goal) { ok, _, err ->
            runOnUiThread {
                if (!ok) toast(err ?: "Could not place call")
            }
        }
    }

    private fun requestOrStartTestAi() {
        if (!CallMindBackend.settings().geminiConfigured) {
            toast("Add your Gemini API key in Settings first")
            selectTab(Tab.SETTINGS)
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingTestAi = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD_AUDIO)
            return
        }
        val goal = callGoalInput.text.toString().trim().takeIf { it.isNotEmpty() }
        CallMindBackend.startTestAiSession(goal) { ok, _, err ->
            runOnUiThread {
                if (ok) {
                    startActivity(
                        Intent(this, InCallActivity::class.java)
                            .putExtra(InCallActivity.EXTRA_TEST_MODE, true),
                    )
                } else {
                    toast(err ?: "Could not start test session")
                }
            }
        }
    }

    private fun requestDialerRole() {
        val roleManager = getSystemService(RoleManager::class.java)
        if (!roleManager.isRoleAvailable(RoleManager.ROLE_DIALER)) {
            toast("This phone does not support setting a default dialer")
            return
        }
        @Suppress("DEPRECATION")
        startActivityForResult(roleManager.createRequestRoleIntent(RoleManager.ROLE_DIALER), REQ_DIALER_ROLE)
    }

    private fun startAudioSetup() {
        if (!ShellLauncher.isOnWifi(this)) {
            showWifiRequired()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
            return
        }
        PairingService.start(this)
        openWirelessDebuggingSettings()
        toast("Turn on Wireless debugging, tap Pair device with pairing code, then enter it in the notification")
    }

    private fun openWirelessDebuggingSettings() {
        val wireless = Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS")
        val target = if (wireless.resolveActivity(packageManager) != null) wireless
        else Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
        runCatching { startActivity(target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { toast("Open Settings -> Developer options -> Wireless debugging") }
    }

    private fun refreshAudioStatus() {
        if (audioStarting) return
        audioStarting = true
        renderSetup()
        CallAudioBridge.checkAndEnsure(this) { status, result ->
            runOnUiThread {
                audioStarting = false
                audioStatus = status
                audioLaunchResult = result
                renderSetup()
            }
        }
    }

    private fun restartAudio() {
        if (audioStarting) return
        audioStarting = true
        renderSetup()
        CallAudioBridge.restart(this) { status, result ->
            runOnUiThread {
                audioStarting = false
                audioStatus = status
                audioLaunchResult = result
                renderSetup()
                when (result) {
                    ShellLauncher.Result.Running -> toast("Call audio helper started")
                    ShellLauncher.Result.NeedsWifi -> showWifiRequired()
                    ShellLauncher.Result.PairingRequired -> toast("Wireless pairing needed. Tap Set up.")
                    ShellLauncher.Result.WirelessDebuggingOff -> showAudioHelpDialog(
                        title = "Turn on Wireless debugging",
                        message = "Wireless debugging is currently turned off, so CallMind AI cannot reach Android's local ADB daemon.\n\n" +
                            "Turn on Wireless debugging in Developer options, then come back to CallMind AI — it will start automatically.\n\n" +
                            "(Tip on Xiaomi/MIUI: turning on \"USB debugging (Security settings)\" lets CallMind AI keep it enabled automatically.)",
                    )
                    is ShellLauncher.Result.Failed -> showAudioHelpDialog(
                        title = "Call audio helper didn't start",
                        message = "Reason: ${result.reason}\n\n" +
                            "If Wireless debugging is on, try toggling Wireless debugging off and back on, or re-pair once.",
                    )
                }
            }
        }
    }

    private fun showAudioHelpDialog(title: String, message: String) {
        if (isFinishing) return
        AlertDialog.Builder(this, R.style.Cm_Dialog)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("Open Developer options") { _, _ -> openWirelessDebuggingSettings() }
            .setNeutralButton("Re-pair") { _, _ ->
                ShellLauncher.clearPairing(this)
                audioLaunchResult = null
                audioStatus = CallAudioBridge.Status.SETUP_REQUIRED
                renderSetup()
                startAudioSetup()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showWifiRequired() {
        if (isFinishing || wifiDialog?.isShowing == true) return
        val wifiOn = runCatching { getSystemService(WifiManager::class.java).isWifiEnabled }.getOrDefault(false)
        wifiDialog = AlertDialog.Builder(this, R.style.Cm_Dialog)
            .setTitle("Connect to Wi-Fi once")
            .setMessage(
                (if (wifiOn) "Wi-Fi is on, but not connected. " else "") +
                    "Android's Wireless debugging only runs on Wi-Fi to launch the call-audio helper. " +
                    "After that, AI calls work on mobile data too until reboot.",
            )
            .setPositiveButton("Open Wi-Fi") { _, _ ->
                val panel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    Intent(Settings.Panel.ACTION_WIFI)
                } else Intent(Settings.ACTION_WIFI_SETTINGS)
                runCatching { startActivity(panel) }
                    .recoverCatching { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
            }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun requestBatteryExemption() {
        @Suppress("BatteryLife")
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        runCatching { startActivity(intent) }
            .onFailure {
                runCatching {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }
            }
    }

    @Deprecated("Minimal permission callback without AndroidX")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        when (requestCode) {
            REQ_CALL_PHONE -> {
                val dial = pendingDial
                pendingDial = null
                if (granted && dial != null) requestOrPlaceCall(dial.first, dial.second)
            }
            REQ_RECORD_AUDIO -> {
                val startTest = pendingTestAi
                pendingTestAi = false
                if (granted && startTest) requestOrStartTestAi()
            }
            REQ_NOTIFICATIONS -> if (granted) startAudioSetup()
        }
    }

    private fun applyDialIntent(intent: Intent) {
        if (intent.action == Intent.ACTION_DIAL) {
            intent.data?.schemeSpecificPart?.let { numberInput.setText(it) }
        }
    }

    private fun formatTime(iso: String): String = runCatching {
        TIME_FMT.format(Instant.parse(iso).atZone(ZoneId.systemDefault()))
    }.getOrDefault(iso.take(16))

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private companion object {
        const val REQ_DIALER_ROLE = 2001
        const val REQ_CALL_PHONE = 2002
        const val REQ_NOTIFICATIONS = 2003
        const val REQ_RECORD_AUDIO = 2004
        val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d, HH:mm")
    }
}
