package com.callmind.ai.ui

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.telecom.Call
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowInsets
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.Button
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.callmind.ai.R
import com.callmind.ai.backend.CallMindBackend
import com.callmind.ai.telecom.CallNotificationManager
import com.callmind.ai.telecom.CallRegistry

class InCallActivity : Activity(), CallRegistry.Listener, CallMindBackend.StateListener {
    private lateinit var stateDot: View
    private lateinit var stateText: TextView
    private lateinit var contactNameText: TextView
    private lateinit var numberText: TextView
    private lateinit var timerText: TextView
    private lateinit var aiStatusBanner: View
    private lateinit var aiWaveView: VoicePulseView
    private lateinit var aiStatusText: TextView
    private lateinit var aiErrorText: TextView
    private lateinit var transcriptScroll: ScrollView
    private lateinit var transcriptContainer: LinearLayout
    private lateinit var aiOrbRing: View
    private lateinit var simPickerPanel: View
    private lateinit var simButtonsContainer: LinearLayout
    private lateinit var rememberSimSwitch: Switch
    private lateinit var ringingRow: View
    private lateinit var activeRow: View
    private lateinit var toggleAiButton: Button
    private lateinit var holdButton: Button
    private lateinit var endButton: Button
    private lateinit var keypad: GridLayout

    private var orbAnimator: ObjectAnimator? = null
    private val handler = Handler(Looper.getMainLooper())
    private var testStartedAtMs = 0L
    private var simPickerCallId: String? = null
    private var preferredCallId: String? = null

    private val ticker = object : Runnable {
        override fun run() {
            renderTimer()
            handler.postDelayed(this, 500)
        }
    }

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(newBase)
        ThemeHelper.applyActivityOverride(this, newBase)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        CallMindBackend.initialize(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        }
        setContentView(R.layout.activity_in_call)
        findViewById<View>(R.id.root).setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            view.setPadding(dp(16) + bars.left, dp(20) + bars.top, dp(16) + bars.right, dp(24) + bars.bottom)
            insets
        }

        stateDot = findViewById(R.id.stateDot)
        stateText = findViewById(R.id.stateText)
        contactNameText = findViewById(R.id.contactNameText)
        numberText = findViewById(R.id.numberText)
        timerText = findViewById(R.id.timerText)
        aiStatusBanner = findViewById(R.id.aiStatusBanner)
        aiWaveView = findViewById<VoicePulseView>(R.id.aiWaveView).apply {
            compact = false
            energy = 0.2f
        }
        aiStatusText = findViewById(R.id.aiStatusText)
        aiErrorText = findViewById(R.id.aiErrorText)
        transcriptScroll = findViewById(R.id.transcriptScroll)
        transcriptContainer = findViewById(R.id.transcriptContainer)
        aiOrbRing = findViewById(R.id.aiOrbRing)
        simPickerPanel = findViewById(R.id.simPickerPanel)
        simButtonsContainer = findViewById(R.id.simButtonsContainer)
        rememberSimSwitch = findViewById(R.id.rememberSimSwitch)
        ringingRow = findViewById(R.id.ringingRow)
        activeRow = findViewById(R.id.activeRow)
        toggleAiButton = findViewById(R.id.toggleAiButton)
        holdButton = findViewById(R.id.holdButton)
        endButton = findViewById(R.id.endButton)
        keypad = findViewById(R.id.keypad)

        findViewById<Button>(R.id.aiAnswerButton).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            val entry = currentCallEntry() ?: return@setOnClickListener
            CallMindBackend.answerWithAi(entry.callId) { res ->
                if (!res.ok) toast(res.error ?: "Could not start AI")
            }
        }
        findViewById<Button>(R.id.answerButton).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            val entry = currentCallEntry() ?: return@setOnClickListener
            CallMindBackend.answerManual(entry.callId)
        }
        findViewById<Button>(R.id.declineButton).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.REJECT)
            val entry = currentCallEntry() ?: return@setOnClickListener
            CallMindBackend.rejectCall(entry.callId) { res ->
                if (!res.ok) handleDeadCallOrToast(entry.callId, res.error)
            }
        }
        toggleAiButton.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val entry = currentCallEntry() ?: return@setOnClickListener
            if (CallMindBackend.isAiActiveFor(entry.callId)) {
                CallMindBackend.stopAiTakeOver(entry.callId)
            } else {
                CallMindBackend.answerWithAi(entry.callId) { res ->
                    if (!res.ok) toast(res.error ?: "Add your Gemini API key in Config")
                }
            }
        }
        holdButton.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val entry = currentCallEntry() ?: return@setOnClickListener
            if (CallRegistry.androidState(entry.call) == Call.STATE_HOLDING) {
                CallMindBackend.unholdCall(entry.callId)
            } else {
                CallMindBackend.holdCall(entry.callId)
            }
        }
        findViewById<Button>(R.id.keypadButton).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            keypad.visibility = if (keypad.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        endButton.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.REJECT)
            val testId = CallMindBackend.activeTestCallId()
            val entry = currentCallEntry()
            if (entry == null && testId != null) {
                CallMindBackend.stopTestAiSession()
                finish()
                return@setOnClickListener
            }
            if (entry == null) {
                finish()
                return@setOnClickListener
            }
            val state = CallRegistry.androidState(entry.call)
            if (state == Call.STATE_DISCONNECTED || state == Call.STATE_DISCONNECTING) {
                CallRegistry.removeById(entry.callId)
                CallNotificationManager.cancel(this, entry.callId)
                render()
                return@setOnClickListener
            }
            endButton.text = "Ending..."
            val action: ((com.callmind.ai.telecom.CallCommandController.Result) -> Unit) -> Unit =
                if (state == Call.STATE_RINGING) {
                    { cb -> CallMindBackend.rejectCall(entry.callId, cb) }
                } else {
                    { cb -> CallMindBackend.hangupCall(entry.callId, cb) }
                }
            action { res ->
                if (!res.ok) {
                    handleDeadCallOrToast(entry.callId, res.error)
                }
            }
        }
        preferredCallId = intent.getStringExtra(CallNotificationManager.EXTRA_CALL_ID)
        buildKeypad()
        if (intent.getBooleanExtra(EXTRA_TEST_MODE, false)) {
            testStartedAtMs = System.currentTimeMillis()
        }
        handleNotificationAction(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra(CallNotificationManager.EXTRA_CALL_ID)?.let { preferredCallId = it }
        handleNotificationAction(intent)
        render()
    }

    private fun currentCallEntry(): CallRegistry.Entry? = CallRegistry.primaryCall(preferredCallId)

    private fun handleDeadCallOrToast(callId: String, error: String?) {
        if (error == "call_not_found") {
            CallRegistry.removeById(callId)
            CallNotificationManager.cancel(this, callId)
            render()
            return
        }
        endButton.text = "End call"
        toast(error ?: "Could not end call")
    }

    private fun handleNotificationAction(src: Intent?) {
        val action = src?.getStringExtra(CallNotificationManager.EXTRA_NOTIFICATION_ACTION) ?: return
        val callId = src.getStringExtra(CallNotificationManager.EXTRA_CALL_ID)
            ?: CallRegistry.snapshot().firstOrNull()?.callId
            ?: return
        // Consume once so config changes / recreations don't re-trigger.
        src.removeExtra(CallNotificationManager.EXTRA_NOTIFICATION_ACTION)
        when (action) {
            CallNotificationManager.ACTION_ANSWER_MANUAL -> CallMindBackend.answerManual(callId)
            CallNotificationManager.ACTION_ANSWER_AI -> {
                CallMindBackend.answerWithAi(callId) { res ->
                    if (!res.ok) toast(res.error ?: "Could not start AI")
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        CallRegistry.addListener(this)
        CallMindBackend.addListener(this)
        render()
        handler.post(ticker)
    }

    override fun onStop() {
        stopOrbPulse()
        handler.removeCallbacks(ticker)
        CallRegistry.removeListener(this)
        CallMindBackend.removeListener(this)
        super.onStop()
    }

    private fun startOrbPulse() {
        if (orbAnimator?.isRunning == true) return
        orbAnimator = ObjectAnimator.ofPropertyValuesHolder(
            aiOrbRing,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 0.92f, 1.18f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.92f, 1.18f),
            PropertyValuesHolder.ofFloat(View.ALPHA, 0.9f, 0.2f),
        ).apply {
            duration = 1_300L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    private fun stopOrbPulse() {
        orbAnimator?.cancel()
        orbAnimator = null
        aiOrbRing.scaleX = 1f
        aiOrbRing.scaleY = 1f
        aiOrbRing.alpha = 0.7f
    }

    override fun onCallsChanged() {
        runOnUiThread(::render)
    }

    override fun onBackendStateChanged() {
        runOnUiThread(::render)
    }

    private fun buildKeypad() {
        listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "*", "0", "#").forEach { digit ->
            keypad.addView(
                Button(this, null, 0, R.style.Cm_Button_Tonal).apply {
                    text = digit
                    textSize = 20f
                    setBackgroundResource(R.drawable.bg_dial_key)
                    setOnClickListener {
                        it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        val entry = currentCallEntry() ?: return@setOnClickListener
                        CallMindBackend.sendDtmf(entry.callId, digit)
                    }
                },
                GridLayout.LayoutParams().apply {
                    width = dp(76)
                    height = dp(52)
                    setMargins(dp(4), dp(4), dp(4), dp(4))
                },
            )
        }
    }

    private fun resolveDisplayName(call: Call, number: String): String? {
        call.details?.callerDisplayName?.trim()?.takeIf { it.isNotEmpty() && it != number }?.let { return it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            call.details?.contactDisplayName?.trim()?.takeIf { it.isNotEmpty() && it != number }?.let { return it }
        }
        if (number.isBlank() || number == "Unknown number") return null
        return runCatching {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
            contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { c -> if (c.moveToFirst()) c.getString(0)?.trim() else null }
        }.getOrNull()?.takeIf { it.isNotBlank() && it != number }
    }

    private fun render() {
        val testId = CallMindBackend.activeTestCallId()
        val entry = currentCallEntry()
        if (entry == null && testId == null) {
            finish()
            return
        }

        if (entry == null && testId != null) {
            if (testStartedAtMs == 0L) testStartedAtMs = System.currentTimeMillis()
            contactNameText.visibility = View.GONE
            numberText.text = "Test AI call"
            numberText.textSize = 26f
            numberText.setTextColor(getColor(R.color.ink))
            stateText.text = "Mic and speaker test"
            stateDot.backgroundTintList = ColorStateList.valueOf(getColor(R.color.live))
            simPickerPanel.visibility = View.GONE
            ringingRow.visibility = View.GONE
            activeRow.visibility = View.GONE
            keypad.visibility = View.GONE
            endButton.text = "End test"
            renderAiBanner(testId)
            renderTimer()
            return
        }

        val callEntry = entry!!
        val call = callEntry.call
        val state = CallRegistry.androidState(call)
        val incoming = call.details.callDirection == Call.Details.DIRECTION_INCOMING
        val aiActive = CallMindBackend.isAiActiveFor(callEntry.callId)
        val canHold = (call.details.callCapabilities and Call.Details.CAPABILITY_HOLD) != 0

        val rawNumber = call.details.handle?.schemeSpecificPart?.takeIf { it.isNotBlank() } ?: "Unknown number"
        val displayName = resolveDisplayName(call, rawNumber)
        if (displayName != null) {
            contactNameText.text = displayName
            contactNameText.visibility = View.VISIBLE
            numberText.text = rawNumber
            numberText.textSize = 14f
            numberText.setTextColor(getColor(R.color.muted))
        } else {
            contactNameText.visibility = View.GONE
            numberText.text = rawNumber
            numberText.textSize = 26f
            numberText.setTextColor(getColor(R.color.ink))
        }
        val (color, label) = when (state) {
            Call.STATE_SELECT_PHONE_ACCOUNT -> R.color.ring to "Select SIM to call"
            Call.STATE_RINGING -> R.color.ring to "Incoming call"
            Call.STATE_DIALING, Call.STATE_CONNECTING -> R.color.ring to (if (aiActive) "Dialing (AI)..." else "Calling...")
            Call.STATE_AUDIO_PROCESSING -> R.color.live to "AI on call, phone silent"
            Call.STATE_ACTIVE -> R.color.live to (if (aiActive) "On call (AI)" else "On call")
            Call.STATE_HOLDING -> R.color.muted to "On hold"
            Call.STATE_DISCONNECTING, Call.STATE_DISCONNECTED -> R.color.muted to "Call ended"
            else -> R.color.muted to (if (incoming) "Incoming call" else "Calling...")
        }
        stateDot.backgroundTintList = ColorStateList.valueOf(getColor(color))
        stateText.text = label

        if (state == Call.STATE_SELECT_PHONE_ACCOUNT) {
            simPickerPanel.visibility = View.VISIBLE
            renderSimPicker(callEntry.callId, call)
        } else {
            simPickerPanel.visibility = View.GONE
            simPickerCallId = null
        }

        val connected = state == Call.STATE_ACTIVE || state == Call.STATE_AUDIO_PROCESSING || state == Call.STATE_HOLDING
        ringingRow.visibility = if (state == Call.STATE_RINGING) View.VISIBLE else View.GONE
        activeRow.visibility = if (connected) View.VISIBLE else View.GONE
        holdButton.visibility = if (canHold || state == Call.STATE_HOLDING) View.VISIBLE else View.GONE
        holdButton.text = if (state == Call.STATE_HOLDING) "Resume" else "Hold"
        toggleAiButton.text = if (aiActive) "Take over" else "Hand to AI"
        endButton.text = if (state == Call.STATE_DISCONNECTING || state == Call.STATE_DISCONNECTED) "Close" else "End call"
        if (!connected) keypad.visibility = View.GONE

        renderAiBanner(callEntry.callId, showWhenActive = aiActive)
        renderTimer()
    }

    private fun renderSimPicker(callId: String, call: Call) {
        if (simPickerCallId == callId && simButtonsContainer.childCount > 0) return
        simPickerCallId = callId
        simButtonsContainer.removeAllViews()
        val options = CallMindBackend.simOptionsForCall(call)
        if (options.isEmpty()) {
            simButtonsContainer.addView(
                TextView(this).apply {
                    text = "No SIM accounts available. Check SIM settings."
                    setTextColor(getColor(R.color.bad))
                    textSize = 13f
                },
            )
            return
        }
        for (option in options) {
            simButtonsContainer.addView(
                Button(this, null, 0, R.style.Cm_Button_Ai).apply {
                    text = option.label
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        dp(48),
                    ).apply {
                        topMargin = dp(8)
                    }
                    setOnClickListener {
                        val remember = rememberSimSwitch.isChecked
                        CallMindBackend.selectSim(callId, option.handle, saveAsDefault = remember) { res ->
                            if (!res.ok) toast(res.error ?: "Failed to select SIM")
                        }
                    }
                },
            )
        }
    }

    private fun renderAiBanner(callId: String, showWhenActive: Boolean = true) {
        val live = CallMindBackend.liveAgentState
        val matches = live.callId == callId
        if (!matches && !showWhenActive) {
            aiStatusBanner.visibility = View.GONE
            aiWaveView.energy = 0.15f
            TranscriptRenderer.render(this, transcriptContainer, emptyList(), "", darkSurface = false)
            stopOrbPulse()
            return
        }
        aiStatusBanner.visibility = View.VISIBLE
        val status = if (matches) live.status else "waiting"
        val lines = if (matches) live.transcript else CallMindBackend.getTranscript(callId)
        val lastRole = lines.lastOrNull()?.role
        val isSpeaking = status == "live" && lastRole == "agent"
        val statusColor = when (status) {
            "live" -> R.color.accent
            "connecting", "reconnecting" -> R.color.ring
            "error" -> R.color.bad
            else -> R.color.muted
        }
        aiStatusText.setTextColor(getColor(statusColor))
        aiStatusText.text = when {
            isSpeaking -> "Speaking"
            status == "live" -> "Listening"
            status == "connecting" -> "Connecting"
            status == "reconnecting" -> "Reconnecting"
            status == "waiting" -> "Preparing AI"
            status == "error" -> "AI unavailable"
            status == "ended" -> "AI stopped"
            else -> status.replaceFirstChar { it.uppercase() }
        }
        aiWaveView.energy = when {
            isSpeaking -> 0.9f
            status == "live" -> 0.56f
            status == "connecting" || status == "reconnecting" -> 0.4f
            status == "waiting" -> 0.28f
            else -> 0.15f
        }
        val err = if (matches) live.error else null
        aiErrorText.visibility = if (!err.isNullOrBlank()) View.VISIBLE else View.GONE
        aiErrorText.text = err.orEmpty()

        val emptyMsg = if (status == "live") "Listening..." else ""
        TranscriptRenderer.render(this, transcriptContainer, lines, emptyMsg, darkSurface = false)
        stopOrbPulse()
        transcriptScroll.post { transcriptScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun renderTimer() {
        val testId = CallMindBackend.activeTestCallId()
        val entry = CallRegistry.snapshot().firstOrNull()
        val since = when {
            entry != null -> entry.call.details.connectTimeMillis
            testId != null -> testStartedAtMs
            else -> 0L
        }
        if (since <= 0L) {
            timerText.text = ""
            return
        }
        val seconds = ((System.currentTimeMillis() - since) / 1000L).coerceAtLeast(0L)
        timerText.text = "%d:%02d".format(seconds / 60, seconds % 60)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        const val EXTRA_TEST_MODE = "extra_test_mode"
    }
}
