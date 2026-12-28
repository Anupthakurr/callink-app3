package com.callmind.ai.ui

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.app.role.RoleManager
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
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.callmind.ai.R
import com.callmind.ai.BuildConfig
import com.callmind.ai.audio.CallAudioBridge
import com.callmind.ai.audio.CallRecorder
import com.callmind.ai.backend.AppSettings
import com.callmind.ai.backend.CallMindBackend
import com.callmind.ai.backend.CallRecord
import com.callmind.ai.backend.KnowledgeDoc
import com.callmind.ai.backend.KnowledgeExtractor
import com.callmind.ai.backend.LocalBackendService
import com.callmind.ai.security.AppSecurity
import com.callmind.ai.shell.PairingService
import com.callmind.ai.shell.ShellLauncher
import com.callmind.ai.telecom.CallRegistry
import com.callmind.ai.update.RemoteConfigManager
import java.io.File
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

class MainActivity : Activity(), CallMindBackend.StateListener, CallRegistry.Listener {
    private class Step(root: View, private val pendingIconRes: Int, title: String) {
        val iconBox: View = root.findViewById(R.id.stepIconBox)
        val icon: ImageView = root.findViewById(R.id.stepIcon)
        val status: TextView = root.findViewById(R.id.stepStatus)
        val action: Button = root.findViewById(R.id.stepAction)

        init {
            root.findViewById<TextView>(R.id.stepTitle).text = title
        }

        fun render(done: Boolean, statusText: String, actionText: String?) {
            status.text = statusText
            iconBox.setBackgroundResource(if (done) R.drawable.bg_step_icon_done else R.drawable.bg_step_icon)
            icon.setImageResource(if (done) R.drawable.ic_check else pendingIconRes)
            icon.imageTintList = ColorStateList.valueOf(
                icon.context.getColor(if (done) R.color.live else R.color.accent),
            )
            action.visibility = if (actionText == null) View.GONE else View.VISIBLE
            if (actionText != null) action.text = actionText
        }
    }

    private enum class Tab { CALL, SALES, STUDIO, HISTORY, SETTINGS }
    private enum class HistoryFilter { ALL, AI, MESSAGES, RECORDINGS }

    private var currentTab = Tab.CALL
    private var historyFilter = HistoryFilter.ALL
    private var audioStatus: CallAudioBridge.Status? = null
    private var audioLaunchResult: ShellLauncher.Result? = null
    private var audioStarting = false
    private var setupExpandedOverride = false
    private var bindingSwitches = false
    private var bindingLanguage = false
    private var selectedVoice = AppSettings.DEFAULT_VOICE
    private var selectedLanguage = AppSettings.DEFAULT_LANGUAGE
    private var selectedSimId = ""

    private lateinit var backendDot: View
    private lateinit var backendStatusText: TextView
    private lateinit var activeCallPill: Button
    private lateinit var statusSummaryRow: View
    private lateinit var statusSummaryDivider: View
    private lateinit var tileDialerText: TextView
    private lateinit var tileAudioText: TextView
    private lateinit var tileAiText: TextView
    private lateinit var setupProgressLabel: TextView
    private lateinit var setupProgressBar: ProgressBar

    private lateinit var mainScroll: View
    private lateinit var navDock: View
    private lateinit var tabCall: View
    private lateinit var tabSales: View
    private lateinit var tabStudio: View
    private lateinit var tabHistory: View
    private lateinit var tabSettings: View
    private lateinit var navCall: View
    private lateinit var navSales: View
    private lateinit var navStudio: View
    private lateinit var navHistory: View
    private lateinit var navSettings: View
    private lateinit var navCallIndicator: View
    private lateinit var navSalesIndicator: View
    private lateinit var navStudioIndicator: View
    private lateinit var navHistoryIndicator: View
    private lateinit var navSettingsIndicator: View
    private lateinit var navCallIcon: ImageView
    private lateinit var navSalesIcon: ImageView
    private lateinit var navStudioIcon: ImageView
    private lateinit var navHistoryIcon: ImageView
    private lateinit var navSettingsIcon: ImageView
    private lateinit var navCallLabel: TextView
    private lateinit var navSalesLabel: TextView
    private lateinit var navStudioLabel: TextView
    private lateinit var navHistoryLabel: TextView
    private lateinit var navSettingsLabel: TextView
    private lateinit var salesController: SalesTabController

    // Voice Studio
    private lateinit var studioStatusDot: View
    private lateinit var studioStatusChip: TextView
    private lateinit var studioTimerText: TextView
    private lateinit var studioConfigMeta: TextView
    private lateinit var studioOrbRing: View
    private lateinit var studioWaveView: VoicePulseView
    private lateinit var studioStateText: TextView
    private lateinit var studioErrorText: TextView
    private lateinit var studioMicMeter: ProgressBar
    private lateinit var studioAiMeter: ProgressBar
    private lateinit var studioPrimaryButton: Button
    private lateinit var studioMuteButton: Button
    private lateinit var studioSpeakerButton: Button
    private lateinit var studioRecordButton: Button
    private lateinit var studioModeInbound: TextView
    private lateinit var studioModeOutbound: TextView
    private lateinit var studioPromptInput: EditText
    private lateinit var studioPresetRow: LinearLayout
    private lateinit var studioVoiceRow: LinearLayout
    private lateinit var studioLanguageText: TextView
    private lateinit var studioLanguageButton: Button
    private lateinit var studioTranscriptHint: TextView
    private lateinit var studioSavedOutputCard: View
    private lateinit var studioSavedOutputTitle: TextView
    private lateinit var studioSavedOutputBody: TextView
    private lateinit var studioTranscriptContainer: LinearLayout
    private lateinit var studioTextTurnInput: EditText
    private lateinit var studioSendTextButton: Button

    private var studioMode = "incoming"
    private var studioMuted = false
    private var studioSpeakerOn = true
    private var lastStudioCallId: String? = null
    private var studioOrbAnimator: ObjectAnimator? = null
    private val studioHandler = Handler(Looper.getMainLooper())
    private val lastMicMeterMs = AtomicLong(0L)
    private val lastAiMeterMs = AtomicLong(0L)
    private val studioTicker = object : Runnable {
        override fun run() {
            renderStudioTimer()
            if (CallMindBackend.activeTestCallId() != null) {
                studioHandler.postDelayed(this, 500)
            }
        }
    }

    private lateinit var setupReadyBar: View
    private lateinit var setupReadyDivider: View
    private lateinit var setupPanel: View
    private lateinit var stepRole: Step
    private lateinit var stepAudio: Step
    private lateinit var stepGemini: Step
    private lateinit var stepBattery: Step

    private lateinit var numberInput: EditText
    private lateinit var toggleDialpadButton: View
    private lateinit var toggleDialpadIcon: ImageView
    private lateinit var dialpadPanel: View
    private lateinit var dialpadGrid: GridLayout
    private lateinit var selectedContactText: TextView
    private lateinit var callGoalInput: EditText
    private lateinit var goalPresetRow: LinearLayout
    private lateinit var autoAnswerSummary: TextView
    private lateinit var homeAutoAnswerSwitch: Switch
    private lateinit var homeRecentCallsEmpty: TextView
    private lateinit var homeRecentCallsContainer: LinearLayout
    private lateinit var themeModeSystem: TextView
    private lateinit var themeModeLight: TextView
    private lateinit var themeModeDark: TextView
    private var dialpadOpen = false

    private lateinit var filterAll: TextView
    private lateinit var filterAi: TextView
    private lateinit var filterMessages: TextView
    private lateinit var filterRecordings: TextView
    private lateinit var historyEmpty: TextView
    private lateinit var historyContainer: LinearLayout

    private lateinit var geminiKeyInput: EditText
    private lateinit var geminiKeyToggle: ImageButton
    private var apiKeyVisible = false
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
    private lateinit var languageSpinner: Spinner
    private lateinit var languageSummaryText: TextView
    private lateinit var callRecordingSwitch: Switch
    private lateinit var recordingSummaryText: TextView
    private lateinit var knowledgeSummaryText: TextView
    private lateinit var knowledgeBudgetBar: ProgressBar
    private lateinit var uploadKnowledgeButton: Button
    private lateinit var knowledgeLoadingRow: View
    private lateinit var knowledgeLoadingWave: VoicePulseView
    private lateinit var knowledgeEmptyText: TextView
    private lateinit var knowledgeDocsContainer: LinearLayout
    private lateinit var updateBanner: View
    private lateinit var updateBannerTitle: TextView
    private lateinit var updateBannerMeta: TextView
    private lateinit var updateBannerButton: Button
    private lateinit var announcementBanner: View
    private lateinit var announcementText: TextView
    private lateinit var announcementDismiss: ImageButton
    private lateinit var appVersionText: TextView
    private lateinit var updateStatusText: TextView
    private lateinit var updateFeedUrlContainer: View
    private lateinit var updateFeedUrlInput: EditText
    private lateinit var updateProgressBar: ProgressBar
    private lateinit var checkUpdatesButton: Button
    private lateinit var installUpdateButton: Button
    private lateinit var launchOverlay: View
    private lateinit var launchLogoAnimView: GoCallSplashView
    private var launchFinished = false

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private var uploadingKnowledge = false
    private var pendingDial: Pair<String, Boolean>? = null
    private var pendingTestAi = false
    private var wifiDialog: AlertDialog? = null
    private var blockingGateDialog: AlertDialog? = null
    private var pendingInstallApk: File? = null
    private var updateDownloading = false
    private var updateChecking = false

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            runOnUiThread {
                wifiDialog?.dismiss()
                if (audioStatus == CallAudioBridge.Status.STOPPED) refreshAudioStatus()
                else renderSetup()
            }
        }
    }

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(newBase)
        ThemeHelper.applyActivityOverride(this, newBase)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_ACTIVE_TAB, currentTab.name)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            window.setWindowAnimations(0)
        }
        val integrity = AppSecurity.check(this)
        if (!BuildConfig.DEBUG && integrity.tampered) {
            AlertDialog.Builder(this, R.style.Cm_Dialog)
                .setTitle("Security check failed")
                .setMessage("This build failed integrity verification and cannot run.")
                .setCancelable(false)
                .setPositiveButton("Close") { _, _ -> finishAffinity() }
                .show()
            return
        }
        CallMindBackend.initialize(this)
        RemoteConfigManager.cleanupStaleApk(this)
        if (savedInstanceState == null) {
            LocalBackendService.start(this)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        }
        setContentView(R.layout.activity_main)
        bindViews()
        populateSettingsFields()
        applyDialIntent(intent)
        val openedFromNotification = applyOpenTabIntent(intent)
        val restoredTab = savedInstanceState?.getString(STATE_ACTIVE_TAB)?.let {
            runCatching { Tab.valueOf(it) }.getOrNull()
        }
        if (!openedFromNotification) {
            selectTab(restoredTab ?: Tab.CALL)
        }
        if (savedInstanceState == null && intent.action != Intent.ACTION_DIAL && !openedFromNotification) {
            playLaunchAnimation()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyDialIntent(intent)
        applyOpenTabIntent(intent)
    }

    private fun applyOpenTabIntent(intent: Intent?): Boolean {
        val target = intent?.getStringExtra(com.callmind.ai.telecom.CallNotificationManager.EXTRA_OPEN_TAB)
            ?: return false
        intent.removeExtra(com.callmind.ai.telecom.CallNotificationManager.EXTRA_OPEN_TAB)
        return when (target) {
            "history" -> {
                selectTab(Tab.HISTORY)
                true
            }
            else -> false
        }
    }

    override fun onResume() {
        super.onResume()
        CallMindBackend.addListener(this)
        CallRegistry.addListener(this)
        salesController.onStart()
        renderHeader()
        renderSetup()
        renderAutoAnswerSummary()
        renderHomeRecentCalls()
        renderAppearancePicker()
        renderHistory()
        renderRecordingSummary()
        renderKnowledgeBase()
        renderStudio()
        renderRemoteConfigUi()
        showBlockingGateIfNeeded()
        maybeAutoCheckUpdates()
        pendingInstallApk?.let { staged ->
            if (RemoteConfigManager.canRequestPackageInstalls(this)) {
                pendingInstallApk = null
                RemoteConfigManager.launchInstaller(this, staged)
            }
        }
        refreshAudioStatus()
        CallAudioPlayer.setListener { state ->
            runOnUiThread {
                if (state.error != null) toast(state.error)
                if (currentTab == Tab.HISTORY && historyFilter == HistoryFilter.RECORDINGS) {
                    updateRecordingPlayerRows(state)
                }
            }
        }
        runCatching {
            getSystemService(ConnectivityManager::class.java).registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
                wifiCallback,
            )
        }
    }

    override fun onPause() {
        studioHandler.removeCallbacks(studioTicker)
        stopStudioOrbPulse()
        if (apiKeyVisible) {
            setApiKeyVisibility(false)
        }
        CallAudioPlayer.setListener(null)
        CallAudioPlayer.stop()
        CallMindBackend.removeListener(this)
        CallRegistry.removeListener(this)
        salesController.onStop()
        runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(wifiCallback) }
        wifiDialog?.dismiss()
        blockingGateDialog?.dismiss()
        blockingGateDialog = null
        super.onPause()
    }

    override fun onBackendStateChanged() {
        renderHeader()
        renderSetup()
        renderAutoAnswerSummary()
        renderHomeRecentCalls()
        renderRecordingSummary()
        renderKnowledgeBase()
        renderStudio()
        if (currentTab == Tab.HISTORY) renderHistory()
    }

    override fun onCallsChanged() {
        runOnUiThread(::renderHeader)
    }

    private fun bindViews() {
        mainScroll = findViewById(R.id.mainScroll)
        navDock = findViewById(R.id.navDock)
        findViewById<View>(R.id.contentHost).setOnApplyWindowInsetsListener { view, insets ->
            val sysBars = insets.getInsets(WindowInsets.Type.systemBars())
            val imeInsets = insets.getInsets(WindowInsets.Type.ime())
            val imeVisible = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.isVisible(WindowInsets.Type.ime())
            } else {
                imeInsets.bottom > sysBars.bottom + dp(48)
            }
            view.setPadding(sysBars.left, sysBars.top, sysBars.right, if (imeVisible) imeInsets.bottom else 0)
            navDock.visibility = if (imeVisible) View.GONE else View.VISIBLE
            navDock.setPadding(dp(8), dp(8), dp(8), dp(8) + sysBars.bottom)
            navDock.layoutParams = navDock.layoutParams.apply {
                height = dp(68) + sysBars.bottom
            }
            mainScroll.setPadding(0, 0, 0, if (imeVisible) dp(24) else dp(88) + sysBars.bottom)
            insets
        }
        launchOverlay = findViewById(R.id.launchOverlay)
        launchLogoAnimView = findViewById(R.id.launchLogoAnimView)
        launchOverlay.setOnClickListener { dismissLaunchOverlay() }

        backendDot = findViewById(R.id.backendDot)
        backendStatusText = findViewById(R.id.backendStatusText)
        activeCallPill = findViewById(R.id.activeCallPill)
        statusSummaryRow = findViewById(R.id.statusSummaryRow)
        statusSummaryDivider = findViewById(R.id.statusSummaryDivider)
        tileDialerText = findViewById(R.id.tileDialerText)
        tileAudioText = findViewById(R.id.tileAudioText)
        tileAiText = findViewById(R.id.tileAiText)
        setupProgressLabel = findViewById(R.id.setupProgressLabel)
        setupProgressBar = findViewById(R.id.setupProgressBar)
        activeCallPill.setOnClickListener {
            if (CallRegistry.snapshot().isEmpty() && CallMindBackend.activeTestCallId() != null) {
                selectTab(Tab.STUDIO)
            } else {
                startActivity(Intent(this, InCallActivity::class.java))
            }
        }

        tabCall = findViewById(R.id.tabCall)
        tabSales = findViewById(R.id.tabSales)
        tabStudio = findViewById(R.id.tabStudio)
        tabHistory = findViewById(R.id.tabHistory)
        tabSettings = findViewById(R.id.tabSettings)
        navCall = findViewById(R.id.navCall)
        navSales = findViewById(R.id.navSales)
        navStudio = findViewById(R.id.navStudio)
        navHistory = findViewById(R.id.navHistory)
        navSettings = findViewById(R.id.navSettings)
        navCallIndicator = findViewById(R.id.navCallIndicator)
        navSalesIndicator = findViewById(R.id.navSalesIndicator)
        navStudioIndicator = findViewById(R.id.navStudioIndicator)
        navHistoryIndicator = findViewById(R.id.navHistoryIndicator)
        navSettingsIndicator = findViewById(R.id.navSettingsIndicator)
        navCallIcon = findViewById(R.id.navCallIcon)
        navSalesIcon = findViewById(R.id.navSalesIcon)
        navStudioIcon = findViewById(R.id.navStudioIcon)
        navHistoryIcon = findViewById(R.id.navHistoryIcon)
        navSettingsIcon = findViewById(R.id.navSettingsIcon)
        navCallLabel = findViewById(R.id.navCallLabel)
        navSalesLabel = findViewById(R.id.navSalesLabel)
        navStudioLabel = findViewById(R.id.navStudioLabel)
        navHistoryLabel = findViewById(R.id.navHistoryLabel)
        navSettingsLabel = findViewById(R.id.navSettingsLabel)
        navCall.setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); selectTab(Tab.CALL) }
        navSales.setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); selectTab(Tab.SALES) }
        navStudio.setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); selectTab(Tab.STUDIO) }
        navHistory.setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); selectTab(Tab.HISTORY) }
        navSettings.setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); selectTab(Tab.SETTINGS) }

        salesController = SalesTabController(
            activity = this,
            root = tabSales,
            io = ioExecutor,
            onRequestCallPhone = {
                requestPermissions(arrayOf(Manifest.permission.CALL_PHONE), REQ_CALL_PHONE)
            },
            onRequestOpenConfig = { selectTab(Tab.SETTINGS) },
        ).also { it.bind() }

        bindStudioViews()

        setupReadyBar = findViewById(R.id.setupReadyBar)
        setupReadyDivider = findViewById(R.id.setupReadyDivider)
        setupPanel = findViewById(R.id.setupPanel)
        val toggleSetup = {
            setupExpandedOverride = !setupExpandedOverride
            renderSetup()
        }
        setupReadyBar.setOnClickListener { toggleSetup() }
        findViewById<View>(R.id.toggleSetupText).setOnClickListener { toggleSetup() }
        stepRole = Step(findViewById(R.id.stepRole), R.drawable.ic_call, "Default phone app")
        stepAudio = Step(findViewById(R.id.stepAudio), R.drawable.ic_wave, "Call audio helper")
        stepGemini = Step(findViewById(R.id.stepGemini), R.drawable.ic_spark, "Gemini Live API key")
        stepBattery = Step(findViewById(R.id.stepBattery), R.drawable.ic_shield, "Background running")

        stepRole.action.setOnClickListener { requestDialerRole() }
        stepAudio.action.setOnClickListener {
            if (audioStatus == CallAudioBridge.Status.STOPPED) restartAudio() else startAudioSetup()
        }
        stepGemini.action.setOnClickListener { selectTab(Tab.SETTINGS) }
        stepBattery.action.setOnClickListener { requestBatteryExemption() }

        numberInput = findViewById(R.id.numberInput)
        toggleDialpadButton = findViewById(R.id.toggleDialpadButton)
        toggleDialpadIcon = findViewById(R.id.toggleDialpadIcon)
        dialpadPanel = findViewById(R.id.dialpadPanel)
        dialpadGrid = findViewById(R.id.dialpadGrid)
        buildDialpad()
        toggleDialpadButton.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            setDialpadOpen(!dialpadOpen)
        }
        findViewById<View>(R.id.dialpadBackspace).apply {
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                deleteDialpadDigit()
            }
            setOnLongClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                numberInput.setText("")
                selectedContactText.visibility = View.GONE
                true
            }
        }
        selectedContactText = findViewById(R.id.selectedContactText)
        findViewById<View>(R.id.openContactsButton).setOnClickListener {
            val intent = Intent(this, ContactsActivity::class.java)
                .putExtra(ContactsActivity.EXTRA_INITIAL_GOAL, callGoalInput.text.toString().trim())
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_PICK_CONTACT)
        }
        callGoalInput = findViewById(R.id.callGoalInput)
        goalPresetRow = findViewById(R.id.goalPresetRow)
        buildGoalPresets()

        findViewById<Button>(R.id.aiCallButton).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            requestOrPlaceCall(numberInput.text.toString(), useAi = true)
        }
        findViewById<Button>(R.id.manualCallButton).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            requestOrPlaceCall(numberInput.text.toString(), useAi = false)
        }
        findViewById<Button>(R.id.testAiButton).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            requestOrStartTestAi()
        }

        findViewById<View>(R.id.homeAutoAnswerRow).setOnClickListener {
            homeAutoAnswerSwitch.toggle()
        }
        autoAnswerSummary = findViewById(R.id.autoAnswerSummary)
        homeRecentCallsEmpty = findViewById(R.id.homeRecentCallsEmpty)
        homeRecentCallsContainer = findViewById(R.id.homeRecentCallsContainer)
        findViewById<View>(R.id.homeSeeAllCalls).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            selectTab(Tab.HISTORY)
        }
        themeModeSystem = findViewById(R.id.themeModeSystem)
        themeModeLight = findViewById(R.id.themeModeLight)
        themeModeDark = findViewById(R.id.themeModeDark)
        themeModeSystem.setOnClickListener { chooseAppearance(ThemeHelper.MODE_SYSTEM, it) }
        themeModeLight.setOnClickListener { chooseAppearance(ThemeHelper.MODE_LIGHT, it) }
        themeModeDark.setOnClickListener { chooseAppearance(ThemeHelper.MODE_DARK, it) }
        renderAppearancePicker()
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
        filterRecordings = findViewById(R.id.filterRecordings)
        historyEmpty = findViewById(R.id.historyEmpty)
        historyContainer = findViewById(R.id.historyContainer)
        filterAll.setOnClickListener { setHistoryFilter(HistoryFilter.ALL) }
        filterAi.setOnClickListener { setHistoryFilter(HistoryFilter.AI) }
        filterMessages.setOnClickListener { setHistoryFilter(HistoryFilter.MESSAGES) }
        filterRecordings.setOnClickListener { setHistoryFilter(HistoryFilter.RECORDINGS) }

        // Settings
        geminiKeyInput = findViewById(R.id.geminiKeyInput)
        geminiKeyToggle = findViewById(R.id.geminiKeyToggle)
        geminiKeyToggle.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            setApiKeyVisibility(!apiKeyVisible)
        }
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
        languageSpinner = findViewById(R.id.languageSpinner)
        languageSummaryText = findViewById(R.id.languageSummaryText)
        setupLanguageSpinner()
        callRecordingSwitch = findViewById(R.id.callRecordingSwitch)
        recordingSummaryText = findViewById(R.id.recordingSummaryText)
        knowledgeSummaryText = findViewById(R.id.knowledgeSummaryText)
        knowledgeBudgetBar = findViewById(R.id.knowledgeBudgetBar)
        uploadKnowledgeButton = findViewById(R.id.uploadKnowledgeButton)
        knowledgeLoadingRow = findViewById(R.id.knowledgeLoadingRow)
        knowledgeLoadingWave = findViewById<VoicePulseView>(R.id.knowledgeLoadingWave).apply { compact = true }
        knowledgeEmptyText = findViewById(R.id.knowledgeEmptyText)
        knowledgeDocsContainer = findViewById(R.id.knowledgeDocsContainer)
        updateBanner = findViewById(R.id.updateBanner)
        updateBannerTitle = findViewById(R.id.updateBannerTitle)
        updateBannerMeta = findViewById(R.id.updateBannerMeta)
        updateBannerButton = findViewById(R.id.updateBannerButton)
        announcementBanner = findViewById(R.id.announcementBanner)
        announcementText = findViewById(R.id.announcementText)
        announcementDismiss = findViewById(R.id.announcementDismiss)
        appVersionText = findViewById(R.id.appVersionText)
        updateStatusText = findViewById(R.id.updateStatusText)
        updateFeedUrlContainer = findViewById(R.id.updateFeedUrlContainer)
        updateFeedUrlInput = findViewById(R.id.updateFeedUrlInput)
        updateProgressBar = findViewById(R.id.updateProgressBar)
        checkUpdatesButton = findViewById(R.id.checkUpdatesButton)
        installUpdateButton = findViewById(R.id.installUpdateButton)

        updateBannerButton.setOnClickListener { startInAppUpdate() }
        announcementDismiss.setOnClickListener {
            val id = RemoteConfigManager.cached(this)?.announcementId.orEmpty()
            RemoteConfigManager.dismissAnnouncement(this, id)
            renderRemoteConfigUi()
        }
        checkUpdatesButton.setOnClickListener { triggerManualUpdateCheck() }
        installUpdateButton.setOnClickListener { startInAppUpdate() }
        if (RemoteConfigManager.isUrlManagedByBuild()) {
            updateFeedUrlContainer.visibility = View.GONE
        } else {
            updateFeedUrlContainer.visibility = View.VISIBLE
            updateFeedUrlInput.setText(RemoteConfigManager.configUrl(this))
        }

        callRecordingSwitch.setOnCheckedChangeListener { _, checked ->
            if (bindingSwitches) return@setOnCheckedChangeListener
            CallMindBackend.setCallRecordingEnabled(checked)
            renderRecordingSummary()
            toast(if (checked) "Call recording ON" else "Call recording OFF")
        }
        findViewById<Button>(R.id.openRecordingsButton).setOnClickListener {
            selectTab(Tab.HISTORY)
            setHistoryFilter(HistoryFilter.RECORDINGS)
        }
        uploadKnowledgeButton.setOnClickListener { openKnowledgeFilePicker() }

        settingsAutoAnswerSwitch.setOnCheckedChangeListener { _, checked ->
            if (bindingSwitches) return@setOnCheckedChangeListener
            syncSwitchStates(checked)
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
        for (model in RemoteConfigManager.effectivePresetModels(this)) {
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

    private fun buildDialpad() {
        dialpadGrid.removeAllViews()
        val keys = listOf(
            "1" to "", "2" to "ABC", "3" to "DEF",
            "4" to "GHI", "5" to "JKL", "6" to "MNO",
            "7" to "PQRS", "8" to "TUV", "9" to "WXYZ",
            "*" to "", "0" to "+", "#" to "",
        )
        keys.forEachIndexed { idx, (digit, letters) ->
            val col = idx % 3
            val row = idx / 3
            val key = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setBackgroundResource(R.drawable.bg_dial_key)
                isClickable = true
                isFocusable = true
                contentDescription = if (letters.isNotEmpty()) "$digit $letters" else digit
                addView(
                    TextView(this@MainActivity).apply {
                        text = digit
                        textSize = 22f
                        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                        setTextColor(getColor(R.color.ink))
                    },
                )
                if (letters.isNotEmpty()) {
                    addView(
                        TextView(this@MainActivity).apply {
                            text = letters
                            textSize = 10f
                            letterSpacing = 0.08f
                            setTextColor(getColor(R.color.muted))
                        },
                    )
                }
                setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    insertDialpadChar(digit)
                }
                if (digit == "0") {
                    setOnLongClickListener {
                        it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        insertDialpadChar("+")
                        true
                    }
                }
            }
            val params = GridLayout.LayoutParams(
                GridLayout.spec(row, 1f),
                GridLayout.spec(col, 1f),
            ).apply {
                width = 0
                height = dp(56)
                setMargins(
                    if (col == 0) 0 else dp(4),
                    if (row == 0) 0 else dp(8),
                    if (col == 2) 0 else dp(4),
                    0,
                )
            }
            dialpadGrid.addView(key, params)
        }
    }

    private fun setDialpadOpen(open: Boolean) {
        dialpadOpen = open
        if (open) {
            getSystemService(InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(numberInput.windowToken, 0)
            numberInput.clearFocus()
        }
        dialpadPanel.visibility = if (open) View.VISIBLE else View.GONE
        if (open) {
            dialpadPanel.alpha = 0f
            dialpadPanel.animate().alpha(1f).setDuration(140L).start()
        }
        toggleDialpadButton.setBackgroundResource(if (open) R.drawable.bg_chip_selected else R.drawable.btn_outline)
        toggleDialpadIcon.imageTintList = ColorStateList.valueOf(getColor(if (open) R.color.accent else R.color.ink))
    }

    private fun insertDialpadChar(ch: String) {
        val editable = numberInput.text
        val start = numberInput.selectionStart.coerceAtLeast(0).coerceAtMost(editable.length)
        val end = numberInput.selectionEnd.coerceAtLeast(0).coerceAtMost(editable.length)
        editable.replace(minOf(start, end), maxOf(start, end), ch)
        selectedContactText.visibility = View.GONE
    }

    private fun deleteDialpadDigit() {
        val editable = numberInput.text
        if (editable.isEmpty()) return
        val start = numberInput.selectionStart.coerceAtLeast(0).coerceAtMost(editable.length)
        val end = numberInput.selectionEnd.coerceAtLeast(0).coerceAtMost(editable.length)
        if (start != end) {
            editable.delete(minOf(start, end), maxOf(start, end))
        } else if (start > 0) {
            editable.delete(start - 1, start)
        } else {
            editable.delete(editable.length - 1, editable.length)
        }
    }

    private fun makeChip(label: String, selected: Boolean, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = 12f
            gravity = Gravity.CENTER
            minHeight = dp(38)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            setBackgroundResource(if (selected) R.drawable.bg_chip_selected else R.drawable.bg_chip_tonal)
            setTextColor(getColor(if (selected) R.color.accent else R.color.ink))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onClick()
            }
        }

    private fun selectTab(tab: Tab) {
        val changed = currentTab != tab
        currentTab = tab
        val activeView = when (tab) {
            Tab.CALL -> tabCall
            Tab.SALES -> tabSales
            Tab.STUDIO -> tabStudio
            Tab.HISTORY -> tabHistory
            Tab.SETTINGS -> tabSettings
        }
        tabCall.visibility = if (tab == Tab.CALL) View.VISIBLE else View.GONE
        tabSales.visibility = if (tab == Tab.SALES) View.VISIBLE else View.GONE
        tabStudio.visibility = if (tab == Tab.STUDIO) View.VISIBLE else View.GONE
        tabHistory.visibility = if (tab == Tab.HISTORY) View.VISIBLE else View.GONE
        tabSettings.visibility = if (tab == Tab.SETTINGS) View.VISIBLE else View.GONE
        if (changed) {
            activeView.alpha = 0.72f
            activeView.animate().alpha(1f).setDuration(140L).start()
            (mainScroll as? android.widget.ScrollView)?.scrollTo(0, 0)
        }

        navCallIndicator.setBackgroundResource(if (tab == Tab.CALL) R.drawable.bg_nav_indicator else 0)
        navSalesIndicator.setBackgroundResource(if (tab == Tab.SALES) R.drawable.bg_nav_indicator else 0)
        navStudioIndicator.setBackgroundResource(if (tab == Tab.STUDIO) R.drawable.bg_nav_indicator else 0)
        navHistoryIndicator.setBackgroundResource(if (tab == Tab.HISTORY) R.drawable.bg_nav_indicator else 0)
        navSettingsIndicator.setBackgroundResource(if (tab == Tab.SETTINGS) R.drawable.bg_nav_indicator else 0)

        val callTint = ColorStateList.valueOf(getColor(if (tab == Tab.CALL) R.color.nav_active_text else R.color.muted))
        val salesTint = ColorStateList.valueOf(getColor(if (tab == Tab.SALES) R.color.nav_active_text else R.color.muted))
        val studioTint = ColorStateList.valueOf(getColor(if (tab == Tab.STUDIO) R.color.nav_active_text else R.color.muted))
        val histTint = ColorStateList.valueOf(getColor(if (tab == Tab.HISTORY) R.color.nav_active_text else R.color.muted))
        val setTint = ColorStateList.valueOf(getColor(if (tab == Tab.SETTINGS) R.color.nav_active_text else R.color.muted))
        navCallIcon.imageTintList = callTint
        navCallLabel.setTextColor(callTint)
        navSalesIcon.imageTintList = salesTint
        navSalesLabel.setTextColor(salesTint)
        navStudioIcon.imageTintList = studioTint
        navStudioLabel.setTextColor(studioTint)
        navHistoryIcon.imageTintList = histTint
        navHistoryLabel.setTextColor(histTint)
        navSettingsIcon.imageTintList = setTint
        navSettingsLabel.setTextColor(setTint)

        if (tab == Tab.CALL) renderHomeRecentCalls()
        if (tab == Tab.SALES) salesController.refresh()
        if (tab == Tab.STUDIO) renderStudio()
        if (tab != Tab.STUDIO) stopStudioOrbPulse()
        if (tab == Tab.HISTORY) renderHistory()
        if (tab == Tab.SETTINGS) {
            renderAppearancePicker()
            populateSettingsFields()
            renderRecordingSummary()
            renderKnowledgeBase()
        }
    }

    // ---- In-App Voice Studio ----

    private fun bindStudioViews() {
        studioStatusDot = findViewById(R.id.studioStatusDot)
        studioStatusChip = findViewById(R.id.studioStatusChip)
        studioTimerText = findViewById(R.id.studioTimerText)
        studioConfigMeta = findViewById(R.id.studioConfigMeta)
        studioOrbRing = findViewById(R.id.studioOrbRing)
        studioWaveView = findViewById<VoicePulseView>(R.id.studioWaveView).apply {
            compact = true
            energy = 0.42f
        }
        studioStateText = findViewById(R.id.studioStateText)
        studioErrorText = findViewById(R.id.studioErrorText)
        studioMicMeter = findViewById(R.id.studioMicMeter)
        studioAiMeter = findViewById(R.id.studioAiMeter)
        studioPrimaryButton = findViewById(R.id.studioPrimaryButton)
        studioMuteButton = findViewById(R.id.studioMuteButton)
        studioSpeakerButton = findViewById(R.id.studioSpeakerButton)
        studioRecordButton = findViewById(R.id.studioRecordButton)
        studioModeInbound = findViewById(R.id.studioModeInbound)
        studioModeOutbound = findViewById(R.id.studioModeOutbound)
        studioPromptInput = findViewById(R.id.studioPromptInput)
        studioPresetRow = findViewById(R.id.studioPresetRow)
        studioVoiceRow = findViewById(R.id.studioVoiceRow)
        studioLanguageText = findViewById(R.id.studioLanguageText)
        studioLanguageButton = findViewById(R.id.studioLanguageButton)
        studioTranscriptHint = findViewById(R.id.studioTranscriptHint)
        studioSavedOutputCard = findViewById(R.id.studioSavedOutputCard)
        studioSavedOutputTitle = findViewById(R.id.studioSavedOutputTitle)
        studioSavedOutputBody = findViewById(R.id.studioSavedOutputBody)
        studioTranscriptContainer = findViewById(R.id.studioTranscriptContainer)
        studioTextTurnInput = findViewById(R.id.studioTextTurnInput)
        studioSendTextButton = findViewById(R.id.studioSendTextButton)

        studioModeInbound.setOnClickListener {
            studioMode = "incoming"
            buildStudioScenarioChips()
            renderStudio()
        }
        studioModeOutbound.setOnClickListener {
            studioMode = "outgoing"
            buildStudioScenarioChips()
            renderStudio()
        }
        studioPrimaryButton.setOnClickListener {
            if (CallMindBackend.activeTestCallId() != null) {
                CallMindBackend.stopTestAiSession()
                studioMicMeter.progress = 0
                studioAiMeter.progress = 0
                renderStudio()
            } else {
                requestOrStartStudioSession()
            }
        }
        studioMuteButton.setOnClickListener {
            studioMuted = !studioMuted
            CallMindBackend.setTestMicMuted(studioMuted)
            if (studioMuted) studioMicMeter.progress = 0
            renderStudioControls()
        }
        studioSpeakerButton.setOnClickListener {
            studioSpeakerOn = !studioSpeakerOn
            CallMindBackend.setTestSpeakerphone(studioSpeakerOn)
            renderStudioControls()
        }
        studioRecordButton.setOnClickListener {
            val next = !CallMindBackend.settings().callRecordingEnabled
            CallMindBackend.setCallRecordingEnabled(next)
            renderRecordingSummary()
            renderStudioControls()
            toast(if (next) "Recording ON for next test call" else "Recording OFF")
        }
        studioLanguageButton.setOnClickListener { showStudioLanguageDialog() }
        studioSendTextButton.setOnClickListener {
            val text = studioTextTurnInput.text.toString().trim()
            if (text.isEmpty()) return@setOnClickListener
            if (CallMindBackend.activeTestCallId() == null) {
                toast("Start a voice test session first")
                return@setOnClickListener
            }
            if (CallMindBackend.sendTestUserText(text)) {
                studioTextTurnInput.setText("")
            } else {
                toast("AI is still connecting—try again in a moment")
            }
        }
        buildStudioScenarioChips()
        buildStudioVoiceChips()
    }

    private fun buildStudioScenarioChips() {
        val presets = if (studioMode == "outgoing") {
            listOf(
                "Book table" to "Ask to book a table for 2 tonight at 8 PM and confirm the booking name.",
                "Pricing pitch" to "Call the prospect, share pricing strictly from the knowledge base, and ask if they want a demo.",
                "Order status" to "Ask for the current status and expected delivery time of my recent order.",
                "Hinglish test" to "Greet naturally and switch smoothly between Hindi and English while confirming tomorrow's appointment.",
            )
        } else {
            listOf(
                "Use Config" to "",
                "Pricing QA" to "Answer caller questions about pricing, plans, and menus strictly from the business knowledge base.",
                "Refund policy" to "Help the caller with refund, cancellation, and support policy questions using the knowledge base.",
                "Urgent msg" to "Act as a receptionist. Ask caller name, reason, callback number, and urgency, then save the message.",
                "Hinglish QA" to "Greet warmly and adapt naturally if the caller speaks Hindi, English, Hinglish, or Maithili.",
            )
        }
        studioPresetRow.removeAllViews()
        for ((label, prompt) in presets) {
            studioPresetRow.addView(
                makeChip(label, selected = false) {
                    studioPromptInput.setText(prompt)
                },
            )
        }
    }

    private fun buildStudioVoiceChips() {
        val activeVoice = CallMindBackend.settings().voice
        studioVoiceRow.removeAllViews()
        for (voice in AppSettings.PRESET_VOICES) {
            studioVoiceRow.addView(
                makeChip(voice, selected = voice == activeVoice) {
                    CallMindBackend.setVoice(voice)
                    selectedVoice = voice
                    buildStudioVoiceChips()
                    renderStudio()
                    toast("Studio voice set to $voice")
                },
            )
        }
    }

    private fun showStudioLanguageDialog() {
        val options = AppSettings.PRESET_LANGUAGES
        val labels = options.map { it.label }.toTypedArray()
        val curCode = CallMindBackend.settings().defaultLanguage
        val checkedIdx = options.indexOfFirst { it.code == curCode }.coerceAtLeast(0)
        AlertDialog.Builder(this, R.style.Cm_Dialog)
            .setTitle("AI Starting Language")
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val chosen = options[which]
                selectedLanguage = chosen.code
                CallMindBackend.setDefaultLanguage(chosen.code)
                renderStudio()
                dialog.dismiss()
                toast("AI starting language: ${chosen.label}")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun requestOrStartStudioSession() {
        if (!CallMindBackend.settings().geminiConfigured) {
            toast("Add your Gemini API key in Config first")
            selectTab(Tab.SETTINGS)
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingTestAi = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD_AUDIO)
            return
        }
        val prompt = studioPromptInput.text.toString().trim().takeIf { it.isNotEmpty() }
        studioErrorText.visibility = View.GONE
        CallMindBackend.startTestAiSession(
            prompt = prompt,
            directionMode = studioMode,
            onInputLevel = { level ->
                val now = SystemClock.elapsedRealtime()
                if (now - lastMicMeterMs.get() > 60L) {
                    lastMicMeterMs.set(now)
                    runOnUiThread {
                        if (currentTab == Tab.STUDIO && !studioMuted) {
                            studioMicMeter.progress = (level * 100f).toInt().coerceIn(0, 100)
                            studioWaveView.energy = (0.45f + level * 0.9f).coerceIn(0.35f, 1.35f)
                        }
                    }
                }
            },
            onOutputLevel = { level ->
                val now = SystemClock.elapsedRealtime()
                if (now - lastAiMeterMs.get() > 60L) {
                    lastAiMeterMs.set(now)
                    runOnUiThread {
                        if (currentTab == Tab.STUDIO) {
                            studioAiMeter.progress = (level * 100f).toInt().coerceIn(0, 100)
                            if (level > 0.04f) {
                                studioWaveView.energy = (0.55f + level * 0.95f).coerceIn(0.45f, 1.35f)
                            }
                        }
                    }
                }
            },
        ) { ok, callId, err ->
            runOnUiThread {
                if (ok && callId != null) {
                    lastStudioCallId = callId
                    CallMindBackend.setTestMicMuted(studioMuted)
                    CallMindBackend.setTestSpeakerphone(studioSpeakerOn)
                    studioHandler.removeCallbacks(studioTicker)
                    studioHandler.post(studioTicker)
                } else {
                    studioErrorText.visibility = View.VISIBLE
                    studioErrorText.text = err ?: "Could not start Voice Studio session"
                }
                renderStudio()
            }
        }
    }

    private fun renderStudio() {
        if (!::studioStatusChip.isInitialized) return
        val s = CallMindBackend.settings()
        val lang = AppSettings.languageByCode(s.defaultLanguage)
        val kb = CallMindBackend.knowledgeContext()
        val docLabel = if (kb.enabledCount == 1) "1 doc" else "${kb.enabledCount} docs"
        studioConfigMeta.text = "${s.voice} · ${lang.promptName} · $docLabel grounded"
        studioLanguageText.text = lang.label

        studioModeInbound.setBackgroundResource(if (studioMode == "incoming") R.drawable.bg_chip_selected else R.drawable.bg_chip_tonal)
        studioModeInbound.setTextColor(getColor(if (studioMode == "incoming") R.color.accent else R.color.ink))
        studioModeOutbound.setBackgroundResource(if (studioMode == "outgoing") R.drawable.bg_chip_selected else R.drawable.bg_chip_tonal)
        studioModeOutbound.setTextColor(getColor(if (studioMode == "outgoing") R.color.accent else R.color.ink))

        buildStudioVoiceChips()
        renderStudioControls()

        val activeId = CallMindBackend.activeTestCallId()
        val agent = CallMindBackend.liveAgentState
        val isStudioActive = activeId != null
        val isOurState = agent.isTestCall && (agent.callId == activeId || agent.callId == lastStudioCallId)

        if (isStudioActive) {
            val connecting = isOurState && agent.status == "connecting"
            val live = isOurState && agent.status == "live"
            studioStatusChip.text = when {
                live -> "Live session"
                connecting -> "Connecting"
                else -> "Starting"
            }
            studioStatusDot.backgroundTintList = ColorStateList.valueOf(
                getColor(if (live) R.color.live else R.color.ring),
            )
            studioStateText.text = when {
                live -> "Speak naturally, barge-in active"
                connecting -> "Connecting to Gemini Live..."
                else -> "Opening microphone and speaker..."
            }
            studioPrimaryButton.text = "End test"
            studioPrimaryButton.setBackgroundResource(R.drawable.btn_end)
            studioTranscriptHint.text = "Live"
            studioErrorText.visibility = View.GONE
            if (currentTab == Tab.STUDIO) {
                startStudioOrbPulse()
                studioWaveView.energy = if (live) 0.72f else 0.48f
                studioHandler.removeCallbacks(studioTicker)
                studioHandler.post(studioTicker)
            }
        } else {
            stopStudioOrbPulse()
            studioWaveView.energy = 0.2f
            studioMicMeter.progress = 0
            studioAiMeter.progress = 0
            val hadError = isOurState && agent.status == "error" && !agent.error.isNullOrBlank()
            studioStatusChip.text = when {
                hadError -> "Error"
                isOurState && agent.status == "ended" -> "Ended"
                else -> "Ready"
            }
            studioStatusDot.backgroundTintList = ColorStateList.valueOf(
                getColor(if (hadError) R.color.bad else R.color.accent),
            )
            studioStateText.text = when {
                hadError -> "Test stopped"
                isOurState && agent.status == "ended" -> "Session finished. Tap to run again."
                !s.geminiConfigured -> "Add your Gemini API key in Config to start"
                else -> "Test your AI call inside the app"
            }
            studioErrorText.visibility = if (hadError) View.VISIBLE else View.GONE
            if (hadError) studioErrorText.text = agent.error
            studioPrimaryButton.text = "Start test call"
            studioPrimaryButton.setBackgroundResource(R.drawable.btn_ai)
            studioTranscriptHint.text = if (lastStudioCallId != null) "Last run" else "Ready"
        }

        val displayCallId = activeId ?: lastStudioCallId
        val lines = if (displayCallId != null) CallMindBackend.getTranscript(displayCallId) else emptyList()
        TranscriptRenderer.render(
            context = this,
            container = studioTranscriptContainer,
            lines = lines,
            emptyLabel = if (isStudioActive) "Say hello or type a test question below..." else "Start a session to test live conversation, voice, knowledge base, and language switching.",
            darkSurface = false,
        )

        val saved = displayCallId?.let { CallMindBackend.getMessage(it) }
        if (saved != null) {
            studioSavedOutputCard.visibility = View.VISIBLE
            studioSavedOutputTitle.text = if (saved.direction == "outgoing") "AI call summary saved" else "AI message saved"
            val parts = buildList {
                saved.callerName?.takeIf { it.isNotBlank() }?.let { add("Name: $it") }
                (saved.reason ?: saved.outcome)?.takeIf { it.isNotBlank() }?.let { add(it) }
                saved.callbackNumber?.takeIf { it.isNotBlank() }?.let { add("Callback: $it") }
                add("Urgency: ${saved.urgency.replaceFirstChar { it.uppercase() }}")
            }
            studioSavedOutputBody.text = parts.joinToString("\n")
        } else {
            studioSavedOutputCard.visibility = View.GONE
        }
        renderStudioTimer()
    }

    private fun renderStudioControls() {
        studioMuteButton.text = if (studioMuted) "Mic: MUTED" else "Mic: ON"
        studioSpeakerButton.text = if (studioSpeakerOn) "Speaker" else "Earpiece"
        val recOn = CallMindBackend.settings().callRecordingEnabled
        studioRecordButton.text = if (recOn) "Rec: ON" else "Rec: OFF"
        val active = CallMindBackend.activeTestCallId() != null
        studioSendTextButton.isEnabled = active
        studioSendTextButton.alpha = if (active) 1f else 0.55f
    }

    private fun renderStudioTimer() {
        if (!::studioTimerText.isInitialized) return
        val started = CallMindBackend.activeTestStartedAtMs()
        if (started <= 0L || CallMindBackend.activeTestCallId() == null) {
            studioTimerText.text = "00:00"
            return
        }
        val elapsedSec = ((System.currentTimeMillis() - started) / 1000L).coerceAtLeast(0L)
        studioTimerText.text = String.format(Locale.US, "%02d:%02d", elapsedSec / 60L, elapsedSec % 60L)
    }

    private fun startStudioOrbPulse() {
        if (studioOrbAnimator?.isRunning == true) return
        studioOrbAnimator = ObjectAnimator.ofPropertyValuesHolder(
            studioOrbRing,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 0.9f, 1.18f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.9f, 1.18f),
            PropertyValuesHolder.ofFloat(View.ALPHA, 0.8f, 0.2f),
        ).apply {
            duration = 1250L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    private fun stopStudioOrbPulse() {
        studioOrbAnimator?.cancel()
        studioOrbAnimator = null
        if (::studioOrbRing.isInitialized) {
            studioOrbRing.scaleX = 1f
            studioOrbRing.scaleY = 1f
            studioOrbRing.alpha = 0.55f
        }
    }

    private fun setupLanguageSpinner() {
        val options = AppSettings.PRESET_LANGUAGES
        val adapter = object : ArrayAdapter<String>(
            this,
            android.R.layout.simple_spinner_item,
            options.map { it.label },
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(4), dp(4), dp(4), dp(4))
                }
                row.addView(
                    textView(options[position].label, 14f, R.color.ink, bold = false).apply {
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    },
                )
                row.addView(
                    textView("▾", 14f, R.color.muted).apply {
                        setPadding(dp(8), 0, dp(2), 0)
                    },
                )
                return row
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val opt = options[position]
                val isSelected = opt.code == selectedLanguage
                return TextView(context).apply {
                    text = opt.label
                    textSize = 14f
                    setTextColor(getColor(if (isSelected) R.color.accent else R.color.ink))
                    if (isSelected) setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setBackgroundColor(getColor(if (isSelected) R.color.accent_soft else R.color.surface))
                    setPadding(dp(16), dp(12), dp(16), dp(12))
                }
            }
        }
        languageSpinner.adapter = adapter
        languageSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (bindingLanguage) return
                val chosen = options[position]
                if (chosen.code != selectedLanguage) {
                    selectedLanguage = chosen.code
                    CallMindBackend.setDefaultLanguage(chosen.code)
                    renderLanguageSummary()
                    toast("AI starting language: ${chosen.label}")
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun renderLanguageSummary() {
        val lang = AppSettings.languageByCode(selectedLanguage)
        languageSummaryText.text = if (lang.code == "auto") {
            "Auto-Detect · mirrors caller's language"
        } else {
            "Starts in ${lang.promptName} · adapts live"
        }
    }

    private fun populateSettingsFields() {
        val s = CallMindBackend.settings()
        selectedVoice = s.voice
        selectedLanguage = s.defaultLanguage
        selectedSimId = s.preferredPhoneAccountId
        geminiKeyInput.setText(s.geminiApiKey)
        geminiModelInput.setText(s.geminiModel)
        maxDurationInput.setText(s.maxCallMinutes.toString())
        autoDelayInput.setText(s.autoAnswerDelaySec.toString())
        ownerNameInput.setText(s.ownerName)
        ownerAboutInput.setText(s.ownerAbout)
        outboundIntroInput.setText(s.outboundIntro)
        syncSwitchStates(s.autoAnswer)
        bindingSwitches = true
        callRecordingSwitch.isChecked = s.callRecordingEnabled
        bindingSwitches = false
        buildModelAndVoiceChips(s.geminiModel)
        buildSimChips()
        val langIdx = AppSettings.PRESET_LANGUAGES.indexOfFirst { it.code == selectedLanguage }.coerceAtLeast(0)
        bindingLanguage = true
        languageSpinner.setSelection(langIdx, false)
        bindingLanguage = false
        renderLanguageSummary()
        renderRecordingSummary()
        renderKnowledgeBase()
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
            defaultLanguage = selectedLanguage,
            maxCallMinutes = maxDurationInput.text.toString().toIntOrNull()?.coerceIn(1, 30) ?: 5,
            autoAnswer = settingsAutoAnswerSwitch.isChecked,
            autoAnswerDelaySec = autoDelayInput.text.toString().toIntOrNull()?.coerceIn(0, 15) ?: 1,
            ownerName = ownerNameInput.text.toString().trim().ifBlank { "Me" },
            ownerAbout = ownerAboutInput.text.toString().trim(),
            outboundIntro = outboundIntroInput.text.toString().trim(),
            preferredPhoneAccountId = selectedSimId,
            callRecordingEnabled = callRecordingSwitch.isChecked,
        )
        CallMindBackend.saveSettings(updated)
        LocalBackendService.start(this)
        syncSwitchStates(updated.autoAnswer)
        renderSetup()
        renderHeader()
        toast("Saved")
    }

    // ---- Render helpers ----

    private fun renderHeader() {
        val cfg = CallMindBackend.settings()
        val hasLiveCall = CallRegistry.snapshot().isNotEmpty() || CallMindBackend.activeTestCallId() != null
        activeCallPill.visibility = if (hasLiveCall) View.VISIBLE else View.GONE

        backendStatusText.text = if (cfg.geminiConfigured) "AI ready" else "Add API key"
        backendDot.backgroundTintList = ColorStateList.valueOf(
            getColor(if (cfg.geminiConfigured) R.color.live else R.color.ring),
        )
    }

    private fun renderAutoAnswerSummary() {
        val s = CallMindBackend.settings()
        val kb = CallMindBackend.knowledgeContext()
        val kbNote = if (kb.enabledCount > 0) {
            val docWord = if (kb.enabledCount == 1) "doc" else "docs"
            " · ${kb.enabledCount} $docWord grounded"
        } else {
            ""
        }
        val delayUnit = if (s.autoAnswerDelaySec == 1) "second" else "seconds"
        autoAnswerSummary.text = when {
            !s.geminiConfigured -> "Add Gemini API key in Config to enable."
            s.autoAnswer -> "Answers after ${s.autoAnswerDelaySec} $delayUnit · ${s.voice} voice$kbNote"
            else -> "Tap AI answer on any incoming call$kbNote"
        }
    }

    private fun chooseAppearance(mode: String, view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        val recreated = ThemeHelper.setMode(this, mode)
        if (!recreated) renderAppearancePicker()
    }

    private fun renderAppearancePicker() {
        if (!::themeModeSystem.isInitialized) return
        val active = ThemeHelper.getMode(this)
        listOf(
            themeModeSystem to (active == ThemeHelper.MODE_SYSTEM),
            themeModeLight to (active == ThemeHelper.MODE_LIGHT),
            themeModeDark to (active == ThemeHelper.MODE_DARK),
        ).forEach { (chip, selected) ->
            chip.setBackgroundResource(if (selected) R.drawable.bg_chip_selected else R.drawable.bg_chip_tonal)
            chip.setTextColor(getColor(if (selected) R.color.accent else R.color.ink))
        }
    }

    private fun renderHomeRecentCalls() {
        if (!::homeRecentCallsContainer.isInitialized) return
        val recent = CallMindBackend.listCalls(20)
            .filter { it.direction != "test" }
            .take(5)
        homeRecentCallsContainer.removeAllViews()
        homeRecentCallsEmpty.visibility = if (recent.isEmpty()) View.VISIBLE else View.GONE
        val canLookup = checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        val nameCache = mutableMapOf<String, String>()

        recent.forEachIndexed { index, call ->
            val label = if (canLookup) {
                nameCache.getOrPut(call.remoteNumber) {
                    runCatching {
                        val uri = Uri.withAppendedPath(
                            android.provider.ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                            Uri.encode(call.remoteNumber),
                        )
                        contentResolver.query(
                            uri,
                            arrayOf(android.provider.ContactsContract.PhoneLookup.DISPLAY_NAME),
                            null,
                            null,
                            null,
                        )?.use { c -> if (c.moveToFirst()) c.getString(0)?.trim() else null }
                    }.getOrNull().takeIf { !it.isNullOrBlank() } ?: call.remoteNumber
                }
            } else {
                call.remoteNumber
            }
            val isMissedOrRejected = call.disconnectCause == "missed" || call.disconnectCause == "rejected" ||
                (call.direction == "incoming" && call.answeredAt.isNullOrBlank() && call.state == "disconnected")
            val dirLabel = when {
                call.disconnectCause == "rejected" -> "Declined"
                isMissedOrRejected -> "Missed"
                call.direction == "incoming" -> "Incoming"
                else -> "Outgoing"
            }
            val meta = buildString {
                append(dirLabel)
                if (call.mode == "ai") append(", AI")
                append(", ").append(formatTime(call.createdAt))
            }

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(60)
                setBackgroundResource(R.drawable.bg_ripple_row)
                isClickable = true
                isFocusable = true
                setPadding(dp(4), dp(8), 0, dp(8))
                setOnClickListener {
                    startActivity(
                        Intent(this@MainActivity, CallDetailActivity::class.java)
                            .putExtra(CallDetailActivity.EXTRA_CALL_ID, call.id),
                    )
                }
            }
            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            }
            infoCol.addView(
                textView(label, 14f, R.color.ink, bold = true).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    fontFeatureSettings = "tnum"
                },
            )
            infoCol.addView(
                textView(meta, 12f, if (isMissedOrRejected) R.color.bad else R.color.muted).apply {
                    setPadding(0, dp(2), 0, 0)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                },
            )
            val aiBtn = Button(this, null, 0, R.style.Cm_Button_Ai).apply {
                text = "AI call"
                textSize = 12f
                minHeight = dp(40)
                minimumHeight = dp(40)
                setPadding(dp(12), 0, dp(12), 0)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(40),
                ).apply {
                    marginEnd = dp(4)
                }
                setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                    showRecentAiCallDialog(label, call.remoteNumber)
                }
            }
            val callBtn = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(48))
                setBackgroundResource(R.drawable.bg_ripple_row)
                isClickable = true
                isFocusable = true
                contentDescription = "Call $label"
                addView(
                    ImageView(this@MainActivity).apply {
                        setImageResource(R.drawable.ic_call)
                        imageTintList = ColorStateList.valueOf(getColor(R.color.ink))
                        layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
                    },
                )
                setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    requestOrPlaceCall(call.remoteNumber, useAi = false)
                }
            }
            row.addView(infoCol)
            row.addView(aiBtn)
            row.addView(callBtn)
            homeRecentCallsContainer.addView(row)
            if (index < recent.lastIndex) {
                homeRecentCallsContainer.addView(listDivider())
            }
        }
    }

    private fun showRecentAiCallDialog(name: String, number: String) {
        if (!CallMindBackend.settings().geminiConfigured) {
            toast("Add your Gemini API key in Config first")
            selectTab(Tab.SETTINGS)
            return
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(4))
        }
        val input = EditText(this).apply {
            setBackgroundResource(R.drawable.bg_field)
            hint = "What should GoCall.AI say or ask?"
            textSize = 14f
            setTextColor(getColor(R.color.ink))
            setHintTextColor(getColor(R.color.hint))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            minLines = 2
            maxLines = 4
            val existing = callGoalInput.text.toString().trim()
            if (existing.isNotEmpty()) setText(existing)
        }
        val presets = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        listOf(
            "Book table" to "Ask to book a table for 2 tonight at 8 PM and confirm the booking.",
            "Reminder" to "Politely remind $name about our meeting tomorrow at 10 AM.",
            "Callback" to "Let $name know I called and ask when is a good time to call back.",
        ).forEach { (chipLabel, prompt) ->
            presets.addView(
                makeChip(chipLabel, selected = false) {
                    input.setText(prompt)
                },
            )
        }
        box.addView(input)
        box.addView(presets)

        AlertDialog.Builder(this, R.style.Cm_Dialog)
            .setTitle("AI call: $name")
            .setMessage(number)
            .setView(box)
            .setPositiveButton("Start AI call") { _, _ ->
                val goal = input.text.toString().trim()
                callGoalInput.setText(goal)
                numberInput.setText(number)
                requestOrPlaceCall(number, useAi = true)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun renderRecordingSummary() {
        val (count, totalBytes) = CallMindBackend.recordingsSummary()
        val enabled = CallMindBackend.settings().callRecordingEnabled
        val stateWord = if (enabled) "ON" else "OFF"
        val label = if (count == 1) "1 recording" else "$count recordings"
        recordingSummaryText.text = "$stateWord · $label (${CallRecorder.formatSize(totalBytes)})"
    }

    private fun renderKnowledgeBase() {
        val docs = CallMindBackend.listKnowledgeDocs()
        val ctx = CallMindBackend.knowledgeContext()
        val fmt = NumberFormat.getIntegerInstance(Locale.US)
        val pct = ((ctx.totalTokens.toDouble() / KnowledgeExtractor.MAX_GROUND_TOKENS.toDouble()) * 100.0)
            .toInt()
            .coerceIn(0, 100)
        knowledgeBudgetBar.progress = pct
        val truncNote = if (ctx.truncated) " · budget cap reached" else ""
        knowledgeSummaryText.text =
            "${ctx.enabledCount}/${docs.size} active · ~${fmt.format(ctx.totalTokens)} / ${fmt.format(KnowledgeExtractor.MAX_GROUND_TOKENS)} tokens$truncNote"
        uploadKnowledgeButton.isEnabled = !uploadingKnowledge
        uploadKnowledgeButton.text = if (uploadingKnowledge) "Extracting..." else "Upload document"
        knowledgeLoadingRow.visibility = if (uploadingKnowledge) View.VISIBLE else View.GONE
        knowledgeLoadingWave.energy = 0.85f

        knowledgeDocsContainer.removeAllViews()
        knowledgeEmptyText.visibility = if (docs.isEmpty()) View.VISIBLE else View.GONE
        for (doc in docs) {
            knowledgeDocsContainer.addView(buildKnowledgeDocRow(doc, fmt))
        }
    }

    private fun buildKnowledgeDocRow(doc: KnowledgeDoc, fmt: NumberFormat): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(
            textView(doc.ext.uppercase(Locale.US), 10f, R.color.accent, bold = true).apply {
                setBackgroundResource(R.drawable.bg_step_icon)
                setPadding(dp(8), dp(4), dp(8), dp(4))
            },
        )
        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(12)
                marginEnd = dp(8)
            }
        }
        infoCol.addView(textView(doc.name, 14f, R.color.ink, bold = true))
        val statusLabel = if (doc.enabled) "Grounded" else "Paused"
        infoCol.addView(
            textView(
                "${CallRecorder.formatSize(doc.sizeBytes)}, ~${fmt.format(doc.tokenCount)} tokens, $statusLabel",
                12f,
                R.color.muted,
            ).apply { setPadding(0, dp(2), 0, 0) },
        )
        top.addView(infoCol)
        val toggle = Switch(this, null, 0, R.style.Cm_Switch).apply {
            isChecked = doc.enabled
            setOnCheckedChangeListener { _, checked ->
                CallMindBackend.setKnowledgeDocEnabled(doc.id, checked)
                renderKnowledgeBase()
                renderAutoAnswerSummary()
            }
        }
        top.addView(toggle)
        card.addView(top)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        val previewBtn = Button(this, null, 0, R.style.Cm_Button_Tonal).apply {
            text = "Preview"
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
            setOnClickListener { showKnowledgePreview(doc.id, fmt) }
        }
        val deleteBtn = Button(this, null, 0, R.style.Cm_Button).apply {
            text = "Delete"
            textSize = 13f
            setTextColor(getColor(R.color.bad))
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(8) }
            setOnClickListener {
                AlertDialog.Builder(this@MainActivity, R.style.Cm_Dialog)
                    .setTitle("Remove document?")
                    .setMessage("Removes \"${doc.name}\" from local ground memory.")
                    .setPositiveButton("Delete") { _, _ ->
                        CallMindBackend.deleteKnowledgeDoc(doc.id)
                        renderKnowledgeBase()
                        renderAutoAnswerSummary()
                        toast("Removed ${doc.name}")
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
        actions.addView(previewBtn)
        actions.addView(deleteBtn)
        card.addView(actions)
        card.addView(listDivider().apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)).apply {
                topMargin = dp(12)
            }
        })
        return card
    }

    private fun showKnowledgePreview(docId: String, fmt: NumberFormat) {
        val doc = CallMindBackend.getKnowledgeDoc(docId) ?: run {
            toast("Document not found")
            return
        }
        val previewText = if (doc.content.length > 8000) {
            doc.content.take(8000) + "\n\n[...showing first 8,000 of ${fmt.format(doc.charCount)} chars...]"
        } else {
            doc.content
        }
        val bodyView = TextView(this).apply {
            text = previewText
            textSize = 12f
            setTextColor(getColor(R.color.ink))
            setTextIsSelectable(true)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            typeface = android.graphics.Typeface.MONOSPACE
        }
        val scroller = android.widget.ScrollView(this).apply { addView(bodyView) }
        AlertDialog.Builder(this, R.style.Cm_Dialog)
            .setTitle("${doc.name} (~${fmt.format(doc.tokenCount)} tok)")
            .setView(scroller)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun openKnowledgeFilePicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf(
                    "application/pdf",
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                    "text/plain",
                    "text/markdown",
                    "text/x-markdown",
                    "text/csv",
                    "application/csv",
                    "text/comma-separated-values",
                    "application/json",
                    "application/octet-stream",
                ),
            )
        }
        runCatching {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_PICK_KNOWLEDGE_DOC)
        }.onFailure {
            toast("No file picker available on this device")
        }
    }

    private fun handlePickedKnowledgeUri(uri: Uri) {
        uploadingKnowledge = true
        renderKnowledgeBase()
        ioExecutor.execute {
            val outcome = runCatching {
                var displayName = uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "document" } ?: "document"
                var reportedSize = -1L
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIdx >= 0 && !c.isNull(nameIdx)) displayName = c.getString(nameIdx)
                        val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeIdx >= 0 && !c.isNull(sizeIdx)) reportedSize = c.getLong(sizeIdx)
                    }
                }
                if (reportedSize > KnowledgeExtractor.MAX_FILE_BYTES) {
                    throw IllegalArgumentException("File exceeds ${KnowledgeExtractor.MAX_FILE_BYTES / (1024 * 1024)} MB limit.")
                }
                val mime = contentResolver.getType(uri)
                val bytes = contentResolver.openInputStream(uri)?.use { stream ->
                    readStreamCapped(stream, KnowledgeExtractor.MAX_FILE_BYTES + 1)
                } ?: throw IllegalArgumentException("Could not open selected file.")
                CallMindBackend.addKnowledgeDocument(displayName, bytes, mime)
            }
            runOnUiThread {
                uploadingKnowledge = false
                renderKnowledgeBase()
                renderAutoAnswerSummary()
                outcome.onSuccess { doc ->
                    val fmt = NumberFormat.getIntegerInstance(Locale.US)
                    toast("Grounded ${doc.name} (~${fmt.format(doc.tokenCount)} tokens)")
                }.onFailure { err ->
                    AlertDialog.Builder(this, R.style.Cm_Dialog)
                        .setTitle("Couldn't add document")
                        .setMessage(err.message ?: "Unsupported or unreadable file.")
                        .setPositiveButton("OK", null)
                        .show()
                }
            }
        }
    }

    private fun readStreamCapped(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
            if (out.size() > maxBytes) {
                throw IllegalArgumentException("File exceeds ${KnowledgeExtractor.MAX_FILE_BYTES / (1024 * 1024)} MB limit.")
            }
        }
        return out.toByteArray()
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
                ShellLauncher.Result.NeedsWifi -> "Stopped (Wireless debugging reset). Connect Wi-Fi once — auto-restarts." to "Start"
                ShellLauncher.Result.WirelessDebuggingOff -> "Wireless debugging is off. Turn it on to auto-restart." to "Start"
                is ShellLauncher.Result.Failed -> "Start failed: ${res.reason}" to "Start"
                else -> "Stopped (Wireless debugging reset). Connect Wi-Fi once to restart." to "Start"
            }
        }
        stepAudio.render(audioReady, aText, aAction)
        stepAudio.action.isEnabled = !audioStarting
        stepGemini.render(
            done = geminiReady,
            statusText = if (geminiReady) "API key saved." else "Needed for Gemini Live voice calls.",
            actionText = if (geminiReady) null else "Add key",
        )
        stepBattery.render(
            done = batteryExempt,
            statusText = if (batteryExempt) "Exempt from battery sleep." else "Prevents OS from stopping auto-answer.",
            actionText = if (batteryExempt) null else "Allow",
        )

        val doneCount = listOf(isDefault, audioReady, geminiReady, batteryExempt).count { it }
        setupProgressBar.progress = doneCount
        setupProgressLabel.text = "$doneCount / 4"

        tileDialerText.text = if (isDefault) "Default" else "Set app"
        tileAudioText.text = when (audioStatus) {
            CallAudioBridge.Status.READY -> "Active"
            CallAudioBridge.Status.SETUP_REQUIRED -> "Pair"
            null -> "..."
            else -> "Stopped"
        }
        tileAiText.text = if (geminiReady) "Ready" else "No key"

        val allDone = doneCount == 4
        val showChecklist = !allDone || setupExpandedOverride
        statusSummaryRow.visibility = if (showChecklist) View.VISIBLE else View.GONE
        statusSummaryDivider.visibility = if (showChecklist) View.VISIBLE else View.GONE
        setupReadyBar.visibility = if (allDone) View.VISIBLE else View.GONE
        setupReadyDivider.visibility = if (allDone) View.VISIBLE else View.GONE
        setupPanel.visibility = if (showChecklist) View.VISIBLE else View.GONE
    }

    private fun setHistoryFilter(filter: HistoryFilter) {
        if (filter != HistoryFilter.RECORDINGS) CallAudioPlayer.stop()
        historyFilter = filter
        listOf(
            filterAll to (filter == HistoryFilter.ALL),
            filterAi to (filter == HistoryFilter.AI),
            filterMessages to (filter == HistoryFilter.MESSAGES),
            filterRecordings to (filter == HistoryFilter.RECORDINGS),
        ).forEach { (view, selected) ->
            view.setBackgroundResource(if (selected) R.drawable.bg_chip_selected else R.drawable.bg_chip_tonal)
            view.setTextColor(getColor(if (selected) R.color.accent else R.color.ink))
        }
        renderHistory()
    }

    private data class RecordingRowViews(
        val callId: String,
        val playIcon: ImageView,
        val seekBar: SeekBar,
        val timeText: TextView,
        val durationMs: Long,
    )

    private val recordingRows = mutableListOf<RecordingRowViews>()

    private fun updateRecordingPlayerRows(state: CallAudioPlayer.PlaybackState) {
        for (row in recordingRows) {
            val isThis = state.callId == row.callId
            val playing = isThis && state.playing
            row.playIcon.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
            val totalMs = if (isThis && state.durationMs > 0) state.durationMs else row.durationMs.toInt()
            val posMs = if (isThis) state.positionMs else 0
            row.seekBar.max = totalMs.coerceAtLeast(1)
            row.seekBar.progress = posMs.coerceIn(0, row.seekBar.max)
            row.timeText.text = "${CallRecorder.formatDuration(posMs.toLong())} / ${CallRecorder.formatDuration(totalMs.toLong())}"
        }
    }

    private fun renderHistory() {
        historyContainer.removeAllViews()
        recordingRows.clear()
        if (historyFilter == HistoryFilter.RECORDINGS) {
            val recordings = CallMindBackend.listRecordedCalls(100)
            historyEmpty.visibility = if (recordings.isEmpty()) View.VISIBLE else View.GONE
            historyEmpty.text = if (CallMindBackend.settings().callRecordingEnabled) {
                "No recordings yet. Make an AI call or Mic Test AI to record it."
            } else {
                "Call recording is OFF. Turn it ON in Config -> Call Recording."
            }
            for (call in recordings) {
                historyContainer.addView(buildRecordingCard(call))
                historyContainer.addView(listDivider())
            }
            return
        }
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
                    append(if (msg.direction == "outgoing") "Summary: " else "Message: ")
                    append(msg.callerName?.takeIf { it.isNotBlank() } ?: msg.remoteNumber)
                }
                card.addView(textView(title, 15f, R.color.ink, bold = true))
                val body = msg.reason ?: msg.outcome ?: "No details"
                card.addView(textView(body, 13f, R.color.muted).apply { setPadding(0, dp(4), 0, 0) })
                val meta = buildString {
                    append(msg.urgency.replaceFirstChar { it.uppercase() })
                    append(", ").append(formatTime(msg.takenAt))
                    if (!msg.callbackNumber.isNullOrBlank()) append(", callback ").append(msg.callbackNumber)
                }
                card.addView(textView(meta, 12f, if (msg.urgency == "high") R.color.bad else R.color.muted).apply {
                    setPadding(0, dp(4), 0, 0)
                })
                historyContainer.addView(card)
                historyContainer.addView(listDivider())
            }
            return
        }

        val mode = if (historyFilter == HistoryFilter.AI) "ai" else null
        val calls = CallMindBackend.listCalls(100, mode)
        historyEmpty.visibility = if (calls.isEmpty()) View.VISIBLE else View.GONE
        historyEmpty.text = if (mode == "ai") "No AI calls yet." else "No calls yet."
        for (call in calls) {
            historyContainer.addView(buildCallCard(call))
            historyContainer.addView(listDivider())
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
            call.direction == "test" -> "Test"
            call.mode == "ai" -> "AI"
            else -> "Manual"
        }
        val badge = textView(badgeText, 11f, if (call.mode == "ai") R.color.accent else R.color.muted, bold = true).apply {
            setBackgroundResource(if (call.mode == "ai") R.drawable.bg_nav_pill_active else R.drawable.bg_status_tile)
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        top.addView(badge)
        card.addView(top)

        val meta = "${call.direction.replaceFirstChar { it.uppercase() }}, ${call.state}, ${formatTime(call.createdAt)}"
        card.addView(textView(meta, 12f, R.color.muted).apply { setPadding(0, dp(4), 0, 0) })
        call.summary?.takeIf { it.isNotBlank() }?.let { summary ->
            card.addView(textView(summary, 13f, R.color.ink).apply { setPadding(0, dp(4), 0, 0) })
        }
        return card
    }

    private fun buildRecordingCard(call: CallRecord): View {
        val path = call.recordingPath.orEmpty()
        val sizeBytes = runCatching { File(path).length() }.getOrDefault(0L)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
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
        top.addView(
            textView(CallRecorder.formatSize(sizeBytes), 12f, R.color.muted),
        )
        card.addView(top)
        card.addView(
            textView("${call.direction.replaceFirstChar { it.uppercase() }}, ${formatTime(call.createdAt)}", 12f, R.color.muted)
                .apply { setPadding(0, dp(2), 0, dp(8)) },
        )

        val playerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val playingNow = CallAudioPlayer.isPlaying(call.id)
        val playIcon = ImageView(this).apply {
            setImageResource(if (playingNow) R.drawable.ic_pause else R.drawable.ic_play)
            imageTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.accent))
            layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
        }
        val playButton = FrameLayout(this).apply {
            setBackgroundResource(R.drawable.bg_step_icon)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            addView(playIcon)
            setOnClickListener { CallAudioPlayer.togglePlay(call.id, path) }
        }
        val seekCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(12)
            }
        }
        val totalMs = call.recordingDurationMs.toInt().coerceAtLeast(1)
        val posMs = CallAudioPlayer.currentPositionMs(call.id)
        val seekBar = SeekBar(this).apply {
            max = totalMs
            progress = posMs.coerceIn(0, max)
            setPadding(0, 0, 0, 0)
            setOnSeekBarChangeListener(
                object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (fromUser) CallAudioPlayer.seekTo(call.id, progress)
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) = Unit
                    override fun onStopTrackingTouch(sb: SeekBar?) = Unit
                },
            )
        }
        val timeText = textView(
            "${CallRecorder.formatDuration(posMs.toLong())} / ${CallRecorder.formatDuration(call.recordingDurationMs)}",
            12f,
            R.color.muted,
        ).apply { fontFeatureSettings = "tnum" }
        seekCol.addView(seekBar)
        seekCol.addView(timeText)
        playerRow.addView(playButton)
        playerRow.addView(seekCol)
        card.addView(playerRow)

        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) }
        }
        val detailsBtn = Button(this, null, 0, R.style.Cm_Button_Tonal).apply {
            text = "Transcript"
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
            setOnClickListener {
                startActivity(
                    Intent(this@MainActivity, CallDetailActivity::class.java)
                        .putExtra(CallDetailActivity.EXTRA_CALL_ID, call.id),
                )
            }
        }
        val deleteBtn = Button(this, null, 0, R.style.Cm_Button).apply {
            text = "Delete"
            textSize = 13f
            setTextColor(getColor(R.color.bad))
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(8) }
            setOnClickListener {
                AlertDialog.Builder(this@MainActivity, R.style.Cm_Dialog)
                    .setTitle("Delete recording?")
                    .setMessage("Deletes the audio file for ${call.remoteNumber}. The transcript stays saved.")
                    .setPositiveButton("Delete") { _, _ ->
                        CallAudioPlayer.stopIfPlaying(call.id)
                        CallMindBackend.deleteRecording(call.id)
                        renderRecordingSummary()
                        renderHistory()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
        actionsRow.addView(detailsBtn)
        actionsRow.addView(deleteBtn)
        card.addView(actionsRow)

        recordingRows.add(RecordingRowViews(call.id, playIcon, seekBar, timeText, call.recordingDurationMs))
        return card
    }

    private fun listDivider(): View = View(this).apply {
        setBackgroundColor(getColor(R.color.line))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1))
    }

    private fun makeCard(onClick: () -> Unit): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundResource(R.drawable.bg_ripple_row)
        isClickable = true
        isFocusable = true
        setPadding(dp(4), dp(12), dp(4), dp(12))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        setOnClickListener { onClick() }
    }

    private fun textView(value: String, sizeSp: Float, colorRes: Int, bold: Boolean = false): TextView =
        TextView(this).apply {
            text = value
            textSize = sizeSp
            setTextColor(getColor(colorRes))
            if (bold) {
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            }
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
            toast("Add your Gemini API key in Config first")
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
        val goal = callGoalInput.text.toString().trim()
        if (goal.isNotEmpty()) {
            studioMode = "outgoing"
            studioPromptInput.setText(goal)
            buildStudioScenarioChips()
        }
        selectTab(Tab.STUDIO)
        requestOrStartStudioSession()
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
                        message = "Wireless debugging is currently turned off, so GoCall.AI cannot reach Android's local ADB daemon.\n\n" +
                            "Turn on Wireless debugging in Developer options, then come back to GoCall.AI — it will start automatically.\n\n" +
                            "(Tip on Xiaomi/MIUI: turning on \"USB debugging (Security settings)\" lets GoCall.AI keep it enabled automatically.)",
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
                if (granted && startTest) requestOrStartStudioSession()
            }
            REQ_NOTIFICATIONS -> if (granted) startAudioSetup()
        }
    }

    @Deprecated("Minimal activity result callback without AndroidX")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        when (requestCode) {
            REQ_PICK_KNOWLEDGE_DOC -> data.data?.let(::handlePickedKnowledgeUri)
            SalesTabController.REQ_PICK_SCHEME_DOC, SalesTabController.REQ_PICK_LEADS_FILE ->
                salesController.handleActivityResult(requestCode, data)
            REQ_PICK_CONTACT -> {
                val number = data.getStringExtra(ContactsActivity.EXTRA_NUMBER).orEmpty()
                val name = data.getStringExtra(ContactsActivity.EXTRA_NAME).orEmpty()
                if (number.isNotBlank()) {
                    numberInput.setText(number)
                    if (name.isNotBlank() && name != number) {
                        selectedContactText.text = "Selected contact: $name"
                        selectedContactText.visibility = View.VISIBLE
                    } else {
                        selectedContactText.visibility = View.GONE
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        studioHandler.removeCallbacksAndMessages(null)
        launchLogoAnimView.stopSequence()
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun playLaunchAnimation() {
        launchFinished = false
        launchOverlay.visibility = View.VISIBLE
        launchOverlay.alpha = 1f
        launchOverlay.scaleX = 1f
        launchOverlay.scaleY = 1f
        launchLogoAnimView.startSequence {
            studioHandler.postDelayed({ dismissLaunchOverlay() }, 180L)
        }
    }

    private fun dismissLaunchOverlay() {
        if (launchFinished) return
        launchFinished = true
        launchOverlay.animate()
            .alpha(0f)
            .scaleX(1.03f)
            .scaleY(1.03f)
            .setDuration(320L)
            .setInterpolator(AccelerateDecelerateInterpolator())
            .withEndAction {
                launchLogoAnimView.stopSequence()
                launchOverlay.visibility = View.GONE
                launchOverlay.scaleX = 1f
                launchOverlay.scaleY = 1f
            }
            .start()
    }

    private fun setApiKeyVisibility(visible: Boolean) {
        apiKeyVisible = visible
        if (visible) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }
        val selStart = geminiKeyInput.selectionStart.coerceAtLeast(0)
        val selEnd = geminiKeyInput.selectionEnd.coerceAtLeast(0)
        val tf = geminiKeyInput.typeface
        geminiKeyInput.inputType = if (visible) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        } else {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        geminiKeyInput.typeface = tf
        geminiKeyInput.setSelection(
            selStart.coerceAtMost(geminiKeyInput.text.length),
            selEnd.coerceAtMost(geminiKeyInput.text.length),
        )
        geminiKeyToggle.setImageResource(if (visible) R.drawable.ic_eye_off else R.drawable.ic_eye)
        geminiKeyToggle.contentDescription = if (visible) "Hide API key" else "Show API key"
    }

    private fun applyDialIntent(intent: Intent) {
        if (intent.action == Intent.ACTION_DIAL) {
            intent.data?.schemeSpecificPart
                ?.filter { it in "0123456789+*#,;" }
                ?.take(32)
                ?.takeIf { it.isNotEmpty() }
                ?.let { numberInput.setText(it) }
        }
    }

    private fun formatTime(iso: String): String = runCatching {
        TIME_FMT.format(Instant.parse(iso).atZone(ZoneId.systemDefault()))
    }.getOrDefault(iso.take(16))

    // ---- Remote Config & Direct Self-Updater ----

    private fun renderRemoteConfigUi() {
        if (!::appVersionText.isInitialized) return
        val cfg = RemoteConfigManager.cached(this)
        val status = RemoteConfigManager.status(this)
        val url = RemoteConfigManager.configUrl(this)
        appVersionText.text = "GoCall.AI v${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})"

        val showAnnouncement = cfg != null &&
            cfg.announcement.isNotBlank() &&
            !RemoteConfigManager.isAnnouncementDismissed(this, cfg.announcementId)
        announcementBanner.visibility = if (showAnnouncement) View.VISIBLE else View.GONE
        if (showAnnouncement && cfg != null) {
            announcementText.text = cfg.announcement
        }

        if (status.updateAvailable && cfg != null) {
            val verLabel = cfg.latestVersionName.ifBlank { "build ${cfg.latestVersionCode}" }
            updateBanner.visibility = View.VISIBLE
            updateBannerTitle.text = if (status.forceUpdate) "Update required · v$verLabel" else "Update available · v$verLabel"
            updateBannerMeta.text = cfg.releaseNotes.ifBlank { "Tap Update to download and verify the latest release." }
            updateBannerButton.isEnabled = !updateDownloading
            updateBannerButton.text = if (updateDownloading) "Downloading..." else "Update"
            installUpdateButton.visibility = View.VISIBLE
            installUpdateButton.isEnabled = !updateDownloading
            installUpdateButton.text = if (updateDownloading) "Downloading..." else "Download & update (v$verLabel)"
        } else {
            updateBanner.visibility = View.GONE
            installUpdateButton.visibility = View.GONE
        }

        updateProgressBar.visibility = if (updateDownloading) View.VISIBLE else View.GONE
        checkUpdatesButton.isEnabled = !updateChecking && !updateDownloading
        checkUpdatesButton.text = if (updateChecking) "Checking..." else "Check for updates"

        val lastMs = RemoteConfigManager.lastCheckMs(this)
        val checkedSuffix = if (lastMs > 0L) {
            " · checked ${formatTime(Instant.ofEpochMilli(lastMs).toString())}"
        } else ""
        updateStatusText.text = when {
            updateDownloading -> "Downloading and verifying update..."
            updateChecking -> "Checking update feed..."
            status.isDisabled -> cfg?.disabledMessage?.ifBlank { "Temporarily unavailable." } ?: "Temporarily unavailable."
            status.forceUpdate && cfg != null -> "Update required to v${cfg.latestVersionName.ifBlank { "build ${cfg.latestVersionCode}" }}"
            status.updateAvailable && cfg != null -> "Update available: v${cfg.latestVersionName.ifBlank { "build ${cfg.latestVersionCode}" }}$checkedSuffix"
            url.isBlank() -> "No update feed URL configured yet (stays fully offline)."
            lastMs > 0L -> "Up to date$checkedSuffix"
            else -> "Ready to check."
        }
    }

    private fun maybeAutoCheckUpdates() {
        if (!RemoteConfigManager.shouldAutoCheck(this)) return
        updateChecking = true
        renderRemoteConfigUi()
        RemoteConfigManager.checkForUpdates(this) { result ->
            runOnUiThread {
                updateChecking = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (result.ok) {
                    buildModelAndVoiceChips(geminiModelInput.text.toString().trim())
                }
                renderRemoteConfigUi()
                showBlockingGateIfNeeded()
            }
        }
    }

    private fun triggerManualUpdateCheck() {
        if (!RemoteConfigManager.isUrlManagedByBuild()) {
            val entered = updateFeedUrlInput.text.toString().trim()
            if (!RemoteConfigManager.setOverrideUrl(this, entered)) {
                toast("Update feed URL must start with https://")
                return
            }
            if (entered.isEmpty()) {
                renderRemoteConfigUi()
                toast("Update feed cleared (offline mode)")
                return
            }
        }
        updateChecking = true
        renderRemoteConfigUi()
        RemoteConfigManager.checkForUpdates(this) { result ->
            runOnUiThread {
                updateChecking = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (result.ok) {
                    buildModelAndVoiceChips(geminiModelInput.text.toString().trim())
                    val st = RemoteConfigManager.status(this)
                    toast(if (st.updateAvailable) "Update available!" else "You're up to date")
                } else {
                    toast(result.error ?: "Update check failed")
                }
                renderRemoteConfigUi()
                showBlockingGateIfNeeded()
            }
        }
    }

    private fun startInAppUpdate() {
        val cfg = RemoteConfigManager.cached(this) ?: return
        val status = RemoteConfigManager.status(this)
        if (!status.updateAvailable) {
            toast("No verified update available")
            return
        }
        if (updateDownloading) return
        updateDownloading = true
        updateProgressBar.isIndeterminate = true
        renderRemoteConfigUi()
        ioExecutor.execute {
            val cachedApk = RemoteConfigManager.cachedVerifiedApk(this, cfg)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (cachedApk != null) {
                    updateDownloading = false
                    updateProgressBar.isIndeterminate = false
                    renderRemoteConfigUi()
                    tryLaunchApkInstaller(cachedApk)
                } else {
                    RemoteConfigManager.downloadAndVerifyApk(
                        context = this,
                        config = cfg,
                        onProgress = { got, total ->
                            runOnUiThread {
                                if (isFinishing || isDestroyed) return@runOnUiThread
                                if (total > 0L) {
                                    updateProgressBar.isIndeterminate = false
                                    updateProgressBar.progress = ((got * 100L) / total).toInt().coerceIn(0, 100)
                                }
                            }
                        },
                        onComplete = { result ->
                            runOnUiThread {
                                updateDownloading = false
                                updateProgressBar.isIndeterminate = false
                                if (isFinishing || isDestroyed) return@runOnUiThread
                                renderRemoteConfigUi()
                                val apk = result.apkFile
                                if (result.ok && apk != null) {
                                    tryLaunchApkInstaller(apk)
                                } else {
                                    toast(result.error ?: "Update download failed")
                                }
                            }
                        },
                    )
                }
            }
        }
    }

    private fun tryLaunchApkInstaller(apkFile: File) {
        if (!RemoteConfigManager.canRequestPackageInstalls(this)) {
            pendingInstallApk = apkFile
            AlertDialog.Builder(this, R.style.Cm_Dialog)
                .setTitle("Allow app updates")
                .setMessage("Enable \"Install unknown apps\" for GoCall.AI once so you can install the verified update.")
                .setPositiveButton("Open settings") { _, _ ->
                    RemoteConfigManager.openInstallPermissionSettings(this)
                }
                .setNegativeButton("Cancel") { _, _ -> pendingInstallApk = null }
                .show()
            return
        }
        if (!RemoteConfigManager.launchInstaller(this, apkFile)) {
            toast("Could not open Android package installer")
        }
    }

    private fun showBlockingGateIfNeeded() {
        val cfg = RemoteConfigManager.cached(this) ?: return
        val status = RemoteConfigManager.status(this)
        if (!status.isDisabled && !status.forceUpdate) {
            blockingGateDialog?.dismiss()
            blockingGateDialog = null
            return
        }
        if (isFinishing || isDestroyed || blockingGateDialog?.isShowing == true) return
        val title = if (status.isDisabled) "GoCall.AI unavailable" else "Update required"
        val body = when {
            status.isDisabled -> cfg.disabledMessage.ifBlank {
                "This version has been paused by the developer. Check again later."
            }
            else -> buildString {
                val ver = cfg.latestVersionName.ifBlank { "build ${cfg.latestVersionCode}" }
                append("Please update to GoCall.AI v$ver to continue.")
                if (cfg.releaseNotes.isNotBlank()) append("\n\n").append(cfg.releaseNotes)
            }
        }
        val builder = AlertDialog.Builder(this, R.style.Cm_Dialog)
            .setTitle(title)
            .setMessage(body)
            .setCancelable(false)
            .setNeutralButton("Check again") { d, _ ->
                d.dismiss()
                blockingGateDialog = null
                triggerManualUpdateCheck()
            }
            .setNegativeButton("Close") { _, _ -> finishAffinity() }
        if (status.forceUpdate && status.updateAvailable) {
            builder.setPositiveButton("Update now") { d, _ ->
                d.dismiss()
                blockingGateDialog = null
                startInAppUpdate()
            }
        }
        blockingGateDialog = builder.show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private companion object {
        const val REQ_DIALER_ROLE = 2001
        const val REQ_CALL_PHONE = 2002
        const val REQ_NOTIFICATIONS = 2003
        const val REQ_RECORD_AUDIO = 2004
        const val REQ_PICK_KNOWLEDGE_DOC = 2005
        const val REQ_PICK_CONTACT = 2006
        const val STATE_ACTIVE_TAB = "active_tab"
        val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d, HH:mm")
    }
}
