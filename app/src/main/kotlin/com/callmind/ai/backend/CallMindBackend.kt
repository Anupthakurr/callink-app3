package com.callmind.ai.backend

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.telecom.Call
import android.telecom.DisconnectCause
import android.util.Log
import com.callmind.ai.agent.GeminiLiveCallAgent
import com.callmind.ai.agent.LocalMicAudioIo
import com.callmind.ai.audio.CallAudioBridge
import com.callmind.ai.audio.MediaStream
import com.callmind.ai.telecom.CallCommandController
import com.callmind.ai.telecom.CallRegistry
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

/**
 * The complete embedded backend living INSIDE the Android app:
 * - SQLite persistence ([CallDatabase])
 * - Settings store ([SettingsStore])
 * - Direct Telecom controller ([CallCommandController])
 * - Internal loopback WebSocket bridge for shell-UID call audio (`CallAudioEngine`)
 * - Gemini Live AI voice agent orchestration for outgoing AI calls, incoming AI auto-answer,
 *   one-tap AI answer, mid-call handoff/takeback, and no-SIM mic/speaker AI testing
 * - Optional on-device REST API + mini web dashboard on port 8787
 */
object CallMindBackend {
    private const val TAG = "CallMindBackend"
    private const val INTERNAL_MEDIA_PORT = 47_822

    interface StateListener {
        fun onBackendStateChanged()
    }

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioWorker = Executors.newCachedThreadPool()
    private val listeners = CopyOnWriteArraySet<StateListener>()

    private var appContext: Context? = null
    private lateinit var db: CallDatabase
    private lateinit var settingsStore: SettingsStore
    private lateinit var controller: CallCommandController

    private var internalMediaServer: EmbeddedHttpServer? = null
    private var restServer: EmbeddedHttpServer? = null

    private val activeAgents = ConcurrentHashMap<String, GeminiLiveCallAgent>()
    private val mediaSockets = ConcurrentHashMap<String, EmbeddedWebSocket>()
    private val aiRequested = ConcurrentHashMap.newKeySet<String>()
    private val aiPrompts = ConcurrentHashMap<String, String>()
    private val aiVoices = ConcurrentHashMap<String, String>()
    private val autoAnswerScheduled = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var testAudioIo: LocalMicAudioIo? = null

    @Volatile
    private var testCallId: String? = null

    @Volatile
    var liveAgentState: AgentLiveState = AgentLiveState()
        private set

    fun initialize(context: Context) {
        synchronized(lock) {
            if (appContext != null) return
            val ctx = context.applicationContext
            appContext = ctx
            db = CallDatabase(ctx)
            settingsStore = SettingsStore(ctx)
            controller = CallCommandController(ctx)
        }
        startInternalMediaServer()
        syncRestServer()
        CallAudioBridge.initialize(context.applicationContext)
    }

    fun addListener(listener: StateListener) {
        listeners.add(listener)
    }

    fun removeListener(listener: StateListener) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        mainHandler.post { listeners.forEach { it.onBackendStateChanged() } }
    }

    // ---- Settings & DB accessors ----

    fun settings(): AppSettings = settingsStore.load()

    fun saveSettings(next: AppSettings) {
        settingsStore.save(next)
        syncRestServer()
        notifyListeners()
    }

    fun setAutoAnswer(enabled: Boolean) {
        settingsStore.setAutoAnswer(enabled)
        notifyListeners()
    }

    fun regenerateApiKey(): String {
        val key = settingsStore.regenerateRestApiKey()
        notifyListeners()
        return key
    }

    fun listCalls(limit: Int = 100, modeFilter: String? = null): List<CallRecord> =
        db.listCalls(limit, modeFilter)

    fun getCall(callId: String): CallRecord? = db.getCall(callId)

    fun getTranscript(callId: String): List<TranscriptLine> =
        if (liveAgentState.callId == callId && liveAgentState.transcript.isNotEmpty()) {
            liveAgentState.transcript
        } else {
            db.getTranscript(callId)
        }

    fun getMessage(callId: String): SavedMessage? = db.getMessage(callId)

    fun listMessages(limit: Int = 100): List<SavedMessage> = db.listMessages(limit)

    fun listEvents(callId: String): List<CallEventRecord> = db.listEvents(callId)

    fun deleteCall(callId: String) {
        db.deleteCall(callId)
        notifyListeners()
    }

    fun internalToken(): String = settingsStore.load().internalToken

    fun internalMediaUrl(callId: String): String? {
        val port = internalMediaServer?.actualPort ?: return null
        if (port <= 0) return null
        return "ws://127.0.0.1:$port/v1/device-media?callId=$callId"
    }

    fun restServerEndpoint(): String? {
        val server = restServer ?: return null
        if (!server.isRunning()) return null
        val s = settingsStore.load()
        val host = if (s.restAllowLan) localIpAddress() ?: "127.0.0.1" else "127.0.0.1"
        return "http://$host:${server.actualPort}"
    }

    fun isRestServerRunning(): Boolean = restServer?.isRunning() == true

    fun isAiActiveFor(callId: String): Boolean =
        aiRequested.contains(callId) || activeAgents.containsKey(callId)

    fun activeTestCallId(): String? = testCallId

    // ---- Call actions ----

    fun listSimOptions(): List<CallCommandController.SimOption> = controller.availableSimAccounts()

    fun simOptionsForCall(call: Call): List<CallCommandController.SimOption> = controller.simOptionsForCall(call)

    fun selectSim(
        callId: String,
        handle: android.telecom.PhoneAccountHandle,
        saveAsDefault: Boolean,
        callback: (CallCommandController.Result) -> Unit = {},
    ) {
        if (saveAsDefault) {
            settingsStore.setPreferredPhoneAccountId(handle.id)
        }
        db.addEvent(callId, "call.sim_selected", mapOf("accountId" to handle.id))
        controller.selectPhoneAccount(callId, handle, callback)
        notifyListeners()
    }

    fun placeCall(
        number: String,
        useAi: Boolean,
        prompt: String? = null,
        voice: String? = null,
        phoneAccountId: String? = null,
        callback: (Boolean, String?, String?) -> Unit, // (ok, callId, error)
    ) {
        val cleanNumber = number.trim()
        if (cleanNumber.isEmpty()) {
            callback(false, null, "Enter a phone number")
            return
        }
        val cfg = settingsStore.load()
        if (useAi && !cfg.geminiConfigured) {
            callback(false, null, "Add your Gemini API key in Settings first")
            return
        }
        val callId = "call_${UUID.randomUUID().toString().take(12)}"
        val now = Instant.now().toString()
        val record = CallRecord(
            id = callId,
            remoteNumber = cleanNumber,
            direction = "outgoing",
            state = "queued",
            mode = if (useAi) "ai" else "manual",
            prompt = prompt?.trim()?.takeIf { it.isNotEmpty() },
            voice = voice?.trim()?.takeIf { it.isNotEmpty() } ?: cfg.voice,
            createdAt = now,
            updatedAt = now,
        )
        db.upsertCall(record)
        db.addEvent(callId, "call.queued", mapOf("number" to cleanNumber, "mode" to record.mode))
        if (useAi) {
            aiRequested.add(callId)
            record.prompt?.let { aiPrompts[callId] = it }
            record.voice?.let { aiVoices[callId] = it }
            updateLiveState(AgentLiveState(callId = callId, status = "waiting", audioStatus = "idle"))
        }

        val targetAccountId = phoneAccountId?.trim()?.takeIf { it.isNotEmpty() } ?: cfg.preferredPhoneAccountId
        controller.dial(callId, cleanNumber, useAi, record.prompt, record.voice, targetAccountId) { result ->
            if (!result.ok) {
                aiRequested.remove(callId)
                db.updateCallState(callId, "failed", endedAt = Instant.now().toString())
                db.addEvent(callId, "call.failed", mapOf("reason" to (result.error ?: "dial_failed")))
                if (liveAgentState.callId == callId) {
                    updateLiveState(AgentLiveState(callId = callId, status = "error", error = result.error))
                }
            }
            notifyListeners()
            callback(result.ok, if (result.ok) callId else null, result.error)
        }
    }

    fun answerManual(callId: String, callback: (CallCommandController.Result) -> Unit = {}) {
        aiRequested.remove(callId)
        db.updateCallMode(callId, "manual")
        controller.answer(callId, callback)
    }

    fun answerWithAi(
        callId: String,
        prompt: String? = null,
        callback: (CallCommandController.Result) -> Unit = {},
    ) {
        val cfg = settingsStore.load()
        if (!cfg.geminiConfigured) {
            callback(CallCommandController.Result(false, "Gemini API key is not set (open Settings)"))
            return
        }
        aiRequested.add(callId)
        prompt?.trim()?.takeIf { it.isNotEmpty() }?.let { aiPrompts[callId] = it }
        db.updateCallMode(callId, "ai", prompt)
        db.addEvent(callId, "ai.requested", mapOf("source" to "answer_with_ai"))
        updateLiveState(AgentLiveState(callId = callId, status = "waiting", audioStatus = "starting"))

        val call = CallRegistry.get(callId)
        if (call != null && CallRegistry.androidState(call) == Call.STATE_RINGING) {
            controller.answer(callId, callback)
        } else {
            // Already active: immediately route audio and start AI
            startAiForActiveCall(callId)
            callback(CallCommandController.Result(true))
        }
    }

    fun stopAiTakeOver(callId: String) {
        aiRequested.remove(callId)
        activeAgents.remove(callId)?.stop()
        CallAudioBridge.stopCallAudio(callId)
        mediaSockets.remove(callId)?.close()
        controller.exitAudioProcessing(callId)
        db.addEvent(callId, "ai.stopped", emptyMap())
        if (liveAgentState.callId == callId) {
            updateLiveState(liveAgentState.copy(status = "ended", audioStatus = "idle"))
        }
        notifyListeners()
    }

    fun rejectCall(callId: String, callback: (CallCommandController.Result) -> Unit = {}) {
        aiRequested.remove(callId)
        controller.reject(callId, callback)
    }

    fun hangupCall(callId: String, callback: (CallCommandController.Result) -> Unit = {}) {
        if (callId == testCallId) {
            stopTestAiSession()
            callback(CallCommandController.Result(true))
            return
        }
        controller.hangup(callId, callback)
    }

    fun holdCall(callId: String, callback: (CallCommandController.Result) -> Unit = {}) =
        controller.hold(callId, callback)

    fun unholdCall(callId: String, callback: (CallCommandController.Result) -> Unit = {}) =
        controller.unhold(callId, callback)

    fun sendDtmf(callId: String, digits: String, callback: (CallCommandController.Result) -> Unit = {}) =
        controller.dtmf(callId, digits, callback)

    // ---- No-SIM Test AI Session (Mic & Speaker) ----

    fun startTestAiSession(prompt: String? = null, callback: (Boolean, String?, String?) -> Unit) {
        val ctx = appContext ?: return callback(false, null, "Backend not initialized")
        val cfg = settingsStore.load()
        if (!cfg.geminiConfigured) {
            callback(false, null, "Add your Gemini API key in Settings first")
            return
        }
        stopTestAiSession()

        val callId = "test_${UUID.randomUUID().toString().take(8)}"
        val now = Instant.now().toString()
        val effectivePrompt = prompt?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { PromptBuilder.outgoingPrompt(cfg.ownerName, it, cfg.outboundIntro, cfg.ownerAbout) }
            ?: PromptBuilder.incomingPrompt(cfg.ownerName, cfg.ownerAbout)

        testCallId = callId
        db.upsertCall(
            CallRecord(
                id = callId,
                remoteNumber = "Mic & Speaker Test",
                direction = "test",
                state = "active",
                mode = "ai",
                prompt = prompt?.trim()?.takeIf { it.isNotEmpty() },
                voice = cfg.voice,
                createdAt = now,
                updatedAt = now,
                answeredAt = now,
            ),
        )
        db.addEvent(callId, "test.started", emptyMap())
        updateLiveState(AgentLiveState(callId = callId, status = "connecting", audioStatus = "starting", isTestCall = true))

        lateinit var agent: GeminiLiveCallAgent
        val micIo = LocalMicAudioIo(
            context = ctx,
            onMicFrame = { frame -> agent.onCallerAudio(frame) },
            onError = { err ->
                updateLiveState(liveAgentState.copy(status = "error", audioStatus = "error", error = err))
                stopTestAiSession()
            },
        )
        testAudioIo = micIo

        agent = GeminiLiveCallAgent(
            GeminiLiveCallAgent.Options(
                callId = callId,
                remoteNumber = "Mic & Speaker Test",
                direction = "test",
                apiKey = cfg.geminiApiKey,
                model = cfg.geminiModel,
                voice = cfg.voice,
                systemPrompt = effectivePrompt,
                ownerName = cfg.ownerName,
                maxDurationMinutes = cfg.maxCallMinutes,
                sink = micIo,
                onStatus = { status, err ->
                    updateLiveState(
                        liveAgentState.copy(
                            callId = callId,
                            status = status,
                            error = err,
                            isTestCall = true,
                        ),
                    )
                },
                onTranscript = { lines ->
                    db.saveTranscript(callId, lines)
                    updateLiveState(liveAgentState.copy(callId = callId, transcript = lines, isTestCall = true))
                },
                onMessageSaved = { msg ->
                    db.saveMessage(msg)
                    notifyListeners()
                },
                onHangupRequested = {
                    mainHandler.post { stopTestAiSession() }
                },
                onEnded = { lines ->
                    db.saveTranscript(callId, lines)
                    db.updateCallState(callId, "disconnected", endedAt = Instant.now().toString())
                    db.addEvent(callId, "test.ended", emptyMap())
                    notifyListeners()
                },
            ),
        )
        activeAgents[callId] = agent
        ioWorker.execute {
            if (micIo.start()) {
                updateLiveState(liveAgentState.copy(audioStatus = "live"))
                agent.start()
                agent.markAudioLive()
            } else {
                activeAgents.remove(callId)
                testCallId = null
                testAudioIo = null
            }
        }
        callback(true, callId, null)
    }

    fun stopTestAiSession() {
        val callId = testCallId ?: return
        testCallId = null
        testAudioIo?.stop()
        testAudioIo = null
        activeAgents.remove(callId)?.stop()
        db.updateCallState(callId, "disconnected", endedAt = Instant.now().toString())
        notifyListeners()
    }

    // ---- Telecom callbacks from CallMindInCallService ----

    fun onCallAdded(callId: String, call: Call, pending: CallRegistry.PendingOutgoing?) {
        val number = call.details.handle?.schemeSpecificPart?.takeIf { it.isNotBlank() } ?: "Unknown"
        val direction = if (call.details.callDirection == Call.Details.DIRECTION_INCOMING) "incoming" else "outgoing"
        val now = Instant.now().toString()
        val existing = db.getCall(callId)
        if (existing == null) {
            val useAi = pending?.useAi == true
            db.upsertCall(
                CallRecord(
                    id = callId,
                    remoteNumber = number,
                    direction = direction,
                    state = CallRegistry.stateWireName(call),
                    mode = if (useAi) "ai" else "manual",
                    prompt = pending?.prompt,
                    voice = pending?.voice,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            if (useAi) {
                aiRequested.add(callId)
                pending?.prompt?.let { aiPrompts[callId] = it }
                pending?.voice?.let { aiVoices[callId] = it }
            }
        }
        db.addEvent(callId, "call.new", mapOf("number" to number, "direction" to direction))
        onCallStateChanged(callId, call)
    }

    fun onCallStateChanged(callId: String, call: Call) {
        val state = CallRegistry.androidState(call)
        val stateName = CallRegistry.stateWireName(call)
        val now = Instant.now().toString()
        val isAnswered = state == Call.STATE_ACTIVE || state == Call.STATE_AUDIO_PROCESSING
        val isEnded = state == Call.STATE_DISCONNECTED

        db.updateCallState(
            callId = callId,
            state = stateName,
            answeredAt = if (isAnswered) now else null,
            endedAt = if (isEnded) now else null,
        )

        val eventName = if (isEnded && CallRegistry.wasRejected(callId)) "call.rejected" else "call.$stateName"
        db.addEvent(callId, eventName, mapOf("state" to stateName))

        // Incoming auto-answer with AI
        val cfg = settingsStore.load()
        if (
            state == Call.STATE_RINGING &&
            call.details.callDirection == Call.Details.DIRECTION_INCOMING &&
            cfg.autoAnswer &&
            cfg.geminiConfigured &&
            !aiRequested.contains(callId) &&
            autoAnswerScheduled.add(callId)
        ) {
            val delayMs = (cfg.autoAnswerDelaySec * 1000L).coerceAtLeast(300L)
            db.addEvent(callId, "ai.auto_answer_scheduled", mapOf("delayMs" to delayMs.toString()))
            mainHandler.postDelayed({
                val current = CallRegistry.get(callId)
                if (current != null && CallRegistry.androidState(current) == Call.STATE_RINGING && settingsStore.load().autoAnswer) {
                    answerWithAi(callId)
                }
            }, delayMs)
        }

        when (state) {
            Call.STATE_ACTIVE -> {
                if (aiRequested.contains(callId)) {
                    startAiForActiveCall(callId)
                }
            }
            Call.STATE_AUDIO_PROCESSING -> {
                if (aiRequested.contains(callId)) {
                    ensureAudioAndAgentRunning(callId)
                }
            }
            Call.STATE_DISCONNECTING, Call.STATE_DISCONNECTED -> {
                cleanupCall(callId)
            }
        }
        notifyListeners()
    }

    fun onCallRemoved(callId: String, call: Call) {
        val code = call.details.disconnectCause.code
        val causeLabel = disconnectCauseName(code)
        val event = if (CallRegistry.wasRejected(callId) || code == DisconnectCause.REJECTED) {
            "call.rejected"
        } else {
            "call.disconnected"
        }
        db.updateCallState(
            callId = callId,
            state = "disconnected",
            disconnectCause = causeLabel,
            endedAt = Instant.now().toString(),
        )
        db.addEvent(callId, event, mapOf("disconnectCause" to causeLabel))
        cleanupCall(callId)
        notifyListeners()
    }

    private fun startAiForActiveCall(callId: String) {
        val routed = controller.enterAudioProcessing(callId)
        if (!routed) {
            Log.w(TAG, "background audio processing refused for $callId; starting audio bridge directly")
            ensureAudioAndAgentRunning(callId)
        }
        // When enterAudioProcessing succeeds, Telecom transitions to STATE_AUDIO_PROCESSING
        // which invokes ensureAudioAndAgentRunning(). Also call it after short fallback just in case.
        mainHandler.postDelayed({
            if (aiRequested.contains(callId) && !activeAgents.containsKey(callId)) {
                ensureAudioAndAgentRunning(callId)
            }
        }, 500)
    }

    private fun ensureAudioAndAgentRunning(callId: String) {
        val cfg = settingsStore.load()
        if (!cfg.geminiConfigured) {
            updateLiveState(AgentLiveState(callId = callId, status = "error", error = "Gemini API key missing"))
            return
        }
        if (activeAgents.containsKey(callId)) return

        val record = db.getCall(callId)
        val direction = record?.direction ?: "incoming"
        val number = record?.remoteNumber ?: "Unknown"
        val customPrompt = aiPrompts[callId] ?: record?.prompt
        val voice = aiVoices[callId] ?: record?.voice ?: cfg.voice
        val systemPrompt = if (direction == "outgoing") {
            PromptBuilder.outgoingPrompt(cfg.ownerName, customPrompt.orEmpty(), cfg.outboundIntro, cfg.ownerAbout)
        } else {
            PromptBuilder.incomingPrompt(cfg.ownerName, cfg.ownerAbout, customPrompt)
        }

        val sink = object : GeminiLiveCallAgent.AudioSink {
            override fun sendAudio(pcm16kFrame: ByteArray) {
                mediaSockets[callId]?.sendBinary(pcm16kFrame)
            }

            override fun clearPlayback() {
                mediaSockets[callId]?.sendText(MediaStream.clearMessage())
            }
        }

        val agent = GeminiLiveCallAgent(
            GeminiLiveCallAgent.Options(
                callId = callId,
                remoteNumber = number,
                direction = direction,
                apiKey = cfg.geminiApiKey,
                model = cfg.geminiModel,
                voice = voice,
                systemPrompt = systemPrompt,
                ownerName = cfg.ownerName,
                maxDurationMinutes = cfg.maxCallMinutes,
                sink = sink,
                onStatus = { status, err ->
                    updateLiveState(
                        liveAgentState.copy(
                            callId = callId,
                            status = status,
                            error = err,
                            isTestCall = false,
                        ),
                    )
                    db.addEvent(callId, "ai.$status", if (err != null) mapOf("error" to err) else emptyMap())
                    notifyListeners()
                },
                onTranscript = { lines ->
                    db.saveTranscript(callId, lines)
                    updateLiveState(liveAgentState.copy(callId = callId, transcript = lines, isTestCall = false))
                },
                onMessageSaved = { msg ->
                    db.saveMessage(msg)
                    db.addEvent(callId, "ai.message_saved", mapOf("urgency" to msg.urgency))
                    notifyListeners()
                },
                onHangupRequested = {
                    controller.hangup(callId) {}
                },
                onEnded = { lines ->
                    db.saveTranscript(callId, lines)
                    notifyListeners()
                },
            ),
        )
        activeAgents[callId] = agent
        updateLiveState(AgentLiveState(callId = callId, status = "connecting", audioStatus = "starting", isTestCall = false))
        agent.start()

        // Start shell-UID call audio capture/injection targeting our embedded loopback WS.
        CallAudioBridge.startCallAudio(callId) { error ->
            db.addEvent(callId, "audio.error", mapOf("error" to error))
            updateLiveState(liveAgentState.copy(callId = callId, audioStatus = "error", error = error))
            notifyListeners()
        }

        // If shell audio socket already connected before agent started, mark live immediately.
        if (mediaSockets.containsKey(callId)) {
            updateLiveState(liveAgentState.copy(audioStatus = "live"))
            agent.markAudioLive()
        }
    }

    private fun cleanupCall(callId: String) {
        autoAnswerScheduled.remove(callId)
        aiRequested.remove(callId)
        aiPrompts.remove(callId)
        aiVoices.remove(callId)
        CallAudioBridge.stopCallAudio(callId)
        mediaSockets.remove(callId)?.close()
        activeAgents.remove(callId)?.stop()
    }

    private fun updateLiveState(next: AgentLiveState) {
        liveAgentState = next
        notifyListeners()
    }

    // ---- Internal loopback WebSocket server for CallAudioEngine ----

    private fun startInternalMediaServer() {
        if (internalMediaServer?.isRunning() == true) return
        val server = EmbeddedHttpServer(
            bindHost = "127.0.0.1",
            preferredPort = INTERNAL_MEDIA_PORT,
            allowEphemeralFallback = true,
            handler = object : EmbeddedHttpServer.RequestHandler {
                override fun handleHttp(req: EmbeddedHttpServer.HttpRequest): EmbeddedHttpServer.HttpResponse =
                    EmbeddedHttpServer.HttpResponse.error(404, "NOT_FOUND", "internal media endpoint only")

                override fun acceptWebSocket(req: EmbeddedHttpServer.HttpRequest, ws: EmbeddedWebSocket): Boolean {
                    if (req.path != "/v1/device-media") return false
                    val token = req.headers["x-device-token"] ?: req.query["token"].orEmpty()
                    if (token != settingsStore.load().internalToken) {
                        Log.w(TAG, "rejected unauthorized loopback media ws")
                        return false
                    }
                    val callId = req.query["callId"].orEmpty()
                    if (callId.isBlank()) return false

                    mediaSockets.put(callId, ws)?.close()
                    Log.i(TAG, "shell audio socket attached for $callId")
                    updateLiveState(liveAgentState.copy(callId = callId, audioStatus = "live"))
                    activeAgents[callId]?.markAudioLive()

                    try {
                        while (true) {
                            when (val frame = ws.readFrame() ?: break) {
                                is EmbeddedWebSocket.Frame.Binary -> {
                                    activeAgents[callId]?.onCallerAudio(frame.bytes)
                                }
                                is EmbeddedWebSocket.Frame.Text -> {
                                    handleMediaControlFrame(callId, frame.text)
                                }
                                EmbeddedWebSocket.Frame.Closed -> break
                            }
                        }
                    } finally {
                        mediaSockets.remove(callId, ws)
                        ws.close()
                    }
                    return true
                }
            },
        )
        server.start()
        internalMediaServer = server
    }

    private fun handleMediaControlFrame(callId: String, text: String) {
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return
        when (json.optString("type")) {
            "status" -> {
                val detail = json.optString("detail")
                Log.i(TAG, "audio status for $callId: ${json.optString("status")} $detail")
                db.addEvent(callId, "audio.live", if (detail.isNotBlank()) mapOf("detail" to detail) else emptyMap())
                updateLiveState(liveAgentState.copy(callId = callId, audioStatus = "live"))
            }
            "error" -> {
                val msg = json.optString("message").ifBlank { "audio engine error" }
                Log.e(TAG, "audio error for $callId: $msg")
                db.addEvent(callId, "audio.error", mapOf("error" to msg))
                updateLiveState(liveAgentState.copy(callId = callId, audioStatus = "error", error = msg))
            }
        }
    }

    // ---- Optional embedded REST API & mini browser console (port 8787) ----

    @Synchronized
    fun syncRestServer() {
        val cfg = settingsStore.load()
        restServer?.stop()
        restServer = null
        if (!cfg.restApiEnabled) return

        val bindHost = if (cfg.restAllowLan) "0.0.0.0" else "127.0.0.1"
        val server = EmbeddedHttpServer(
            bindHost = bindHost,
            preferredPort = cfg.restPort,
            allowEphemeralFallback = true,
            handler = RestRequestHandler(),
        )
        if (server.start()) restServer = server
    }

    private class RestRequestHandler : EmbeddedHttpServer.RequestHandler {
        override fun acceptWebSocket(req: EmbeddedHttpServer.HttpRequest, ws: EmbeddedWebSocket): Boolean = false

        override fun handleHttp(req: EmbeddedHttpServer.HttpRequest): EmbeddedHttpServer.HttpResponse {
            if (req.method == "OPTIONS") return EmbeddedHttpServer.HttpResponse(204, body = "")
            if (req.path == "/health") {
                return EmbeddedHttpServer.HttpResponse.json(
                    200,
                    JSONObject()
                        .put("ok", true)
                        .put("service", "callmind-embedded")
                        .put("version", "1.0.0"),
                )
            }
            if (req.path == "/" || req.path == "/console") {
                return EmbeddedHttpServer.HttpResponse.html(MINI_CONSOLE_HTML)
            }
            if (!req.path.startsWith("/v1/")) {
                return EmbeddedHttpServer.HttpResponse.error(404, "NOT_FOUND", "route not found")
            }

            // Auth check for /v1/*
            val cfg = settingsStore.load()
            val bearer = req.headers["authorization"]?.removePrefix("Bearer ")?.trim()
            val supplied = req.headers["x-api-key"] ?: bearer ?: req.query["apiKey"]
            if (supplied != cfg.restApiKey) {
                return EmbeddedHttpServer.HttpResponse.error(401, "UNAUTHORIZED", "valid API key required")
            }

            val segments = req.path.trim('/').split('/')
            return when {
                req.method == "GET" && req.path == "/v1/status" -> handleStatus()
                req.method == "GET" && req.path == "/v1/calls" -> {
                    val limit = req.query["limit"]?.toIntOrNull() ?: 50
                    val arr = JSONArray().apply { listCalls(limit).forEach { put(it.toJson()) } }
                    EmbeddedHttpServer.HttpResponse.json(200, JSONObject().put("calls", arr))
                }
                req.method == "POST" && req.path == "/v1/calls" -> handleCreateCall(req)
                req.method == "GET" && req.path == "/v1/messages" -> {
                    val limit = req.query["limit"]?.toIntOrNull() ?: 50
                    val arr = JSONArray().apply { listMessages(limit).forEach { put(it.toJson()) } }
                    EmbeddedHttpServer.HttpResponse.json(200, JSONObject().put("messages", arr))
                }
                req.method == "GET" && req.path == "/v1/settings" ->
                    EmbeddedHttpServer.HttpResponse.json(200, JSONObject().put("settings", cfg.toPublicJson()))
                req.method == "PUT" && req.path == "/v1/settings" -> handleUpdateSettings(req)
                segments.size == 3 && segments[1] == "calls" && req.method == "GET" -> {
                    val id = segments[2]
                    val call = getCall(id) ?: return EmbeddedHttpServer.HttpResponse.error(404, "NOT_FOUND", "call not found")
                    val obj = JSONObject()
                        .put("call", call.toJson())
                        .put("transcript", TranscriptLine.listToJson(getTranscript(id)))
                        .put("message", getMessage(id)?.toJson() ?: JSONObject.NULL)
                    EmbeddedHttpServer.HttpResponse.json(200, obj)
                }
                segments.size == 4 && segments[1] == "calls" -> handleCallSubroute(segments[2], segments[3], req)
                else -> EmbeddedHttpServer.HttpResponse.error(404, "NOT_FOUND", "route not found")
            }
        }

        private fun handleStatus(): EmbeddedHttpServer.HttpResponse {
            val ctx = appContext
            val audioStatus = if (ctx != null) CallAudioBridge.status(ctx).name.lowercase() else "unknown"
            val cfg = settingsStore.load()
            val obj = JSONObject()
                .put("ok", true)
                .put("embedded", true)
                .put("geminiConfigured", cfg.geminiConfigured)
                .put("model", cfg.geminiModel)
                .put("autoAnswer", cfg.autoAnswer)
                .put("audioStatus", audioStatus)
                .put("activeCalls", JSONArray().apply { CallRegistry.snapshot().forEach { put(it.callId) } })
                .put("aiStatus", liveAgentState.status)
                .put("aiCallId", liveAgentState.callId ?: JSONObject.NULL)
            return EmbeddedHttpServer.HttpResponse.json(200, obj)
        }

        private fun handleCreateCall(req: EmbeddedHttpServer.HttpRequest): EmbeddedHttpServer.HttpResponse {
            val body = runCatching { JSONObject(req.body) }.getOrNull()
                ?: return EmbeddedHttpServer.HttpResponse.error(400, "INVALID_JSON", "invalid JSON")
            val to = body.optString("to").trim()
            if (to.isEmpty()) return EmbeddedHttpServer.HttpResponse.error(400, "VALIDATION_ERROR", "`to` is required")
            val useAi = body.optBoolean("ai", true)
            val prompt = body.optString("prompt").takeIf { it.isNotBlank() }
            val voice = body.optString("voice").takeIf { it.isNotBlank() }
            val phoneAccountId = body.optString("phoneAccountId").takeIf { it.isNotBlank() }
                ?: body.optString("sim").takeIf { it.isNotBlank() }
            var result: Triple<Boolean, String?, String?> = Triple(false, null, "timeout")
            val latch = java.util.concurrent.CountDownLatch(1)
            placeCall(to, useAi, prompt, voice, phoneAccountId) { ok, callId, err ->
                result = Triple(ok, callId, err)
                latch.countDown()
            }
            latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
            return if (result.first && result.second != null) {
                EmbeddedHttpServer.HttpResponse.json(
                    202,
                    JSONObject().put("call", getCall(result.second!!)?.toJson() ?: JSONObject()),
                )
            } else {
                EmbeddedHttpServer.HttpResponse.error(409, "DIAL_FAILED", result.third ?: "failed to dial")
            }
        }

        private fun handleUpdateSettings(req: EmbeddedHttpServer.HttpRequest): EmbeddedHttpServer.HttpResponse {
            val body = runCatching { JSONObject(req.body) }.getOrNull()
                ?: return EmbeddedHttpServer.HttpResponse.error(400, "INVALID_JSON", "invalid JSON")
            val cur = settingsStore.load()
            val updated = cur.copy(
                geminiApiKey = if (body.has("geminiApiKey")) body.optString("geminiApiKey") else cur.geminiApiKey,
                geminiModel = if (body.has("geminiModel")) body.optString("geminiModel") else cur.geminiModel,
                voice = if (body.has("voice")) body.optString("voice") else cur.voice,
                ownerName = if (body.has("ownerName")) body.optString("ownerName") else cur.ownerName,
                ownerAbout = if (body.has("ownerAbout")) body.optString("ownerAbout") else cur.ownerAbout,
                autoAnswer = if (body.has("autoAnswer")) body.optBoolean("autoAnswer") else cur.autoAnswer,
                outboundIntro = if (body.has("outboundIntro")) body.optString("outboundIntro") else cur.outboundIntro,
                preferredPhoneAccountId = if (body.has("preferredPhoneAccountId")) body.optString("preferredPhoneAccountId") else cur.preferredPhoneAccountId,
            )
            saveSettings(updated)
            return EmbeddedHttpServer.HttpResponse.json(200, JSONObject().put("settings", settingsStore.load().toPublicJson()))
        }

        private fun handleCallSubroute(callId: String, action: String, req: EmbeddedHttpServer.HttpRequest): EmbeddedHttpServer.HttpResponse {
            val call = getCall(callId) ?: return EmbeddedHttpServer.HttpResponse.error(404, "NOT_FOUND", "call not found")
            if (req.method == "GET" && action == "transcript") {
                return EmbeddedHttpServer.HttpResponse.json(
                    200,
                    JSONObject().put("transcript", TranscriptLine.listToJson(getTranscript(callId))),
                )
            }
            if (req.method == "GET" && action == "events") {
                val arr = JSONArray().apply { listEvents(callId).forEach { put(it.toJson()) } }
                return EmbeddedHttpServer.HttpResponse.json(200, JSONObject().put("events", arr))
            }
            if (action == "agent") {
                return when (req.method) {
                    "POST" -> {
                        val prompt = runCatching { JSONObject(req.body).optString("prompt") }.getOrNull()
                        answerWithAi(callId, prompt)
                        EmbeddedHttpServer.HttpResponse.json(202, JSONObject().put("accepted", true).put("call", call.toJson()))
                    }
                    "DELETE" -> {
                        stopAiTakeOver(callId)
                        EmbeddedHttpServer.HttpResponse(204, body = "")
                    }
                    else -> EmbeddedHttpServer.HttpResponse.error(404, "NOT_FOUND", "route not found")
                }
            }
            if (req.method != "POST") return EmbeddedHttpServer.HttpResponse.error(404, "NOT_FOUND", "route not found")
            when (action) {
                "answer" -> {
                    val ai = runCatching { JSONObject(req.body).optBoolean("ai", false) }.getOrDefault(false)
                    if (ai) answerWithAi(callId) else answerManual(callId)
                }
                "reject" -> rejectCall(callId)
                "hangup" -> hangupCall(callId)
                "hold" -> holdCall(callId)
                "unhold" -> unholdCall(callId)
                "dtmf" -> {
                    val digits = runCatching { JSONObject(req.body).optString("digits") }.getOrDefault("")
                    if (digits.isBlank()) return EmbeddedHttpServer.HttpResponse.error(400, "VALIDATION_ERROR", "digits required")
                    sendDtmf(callId, digits)
                }
                else -> return EmbeddedHttpServer.HttpResponse.error(404, "NOT_FOUND", "unknown action")
            }
            return EmbeddedHttpServer.HttpResponse.json(202, JSONObject().put("accepted", true))
        }
    }

    private fun disconnectCauseName(code: Int): String = when (code) {
        DisconnectCause.LOCAL -> "local"
        DisconnectCause.REMOTE -> "remote"
        DisconnectCause.REJECTED -> "rejected"
        DisconnectCause.MISSED -> "missed"
        DisconnectCause.BUSY -> "busy"
        DisconnectCause.ERROR -> "error"
        DisconnectCause.CANCELED -> "canceled"
        else -> "code_$code"
    }

    private fun localIpAddress(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { !it.isLoopbackAddress && it is Inet4Address }
            ?.hostAddress
    }.getOrNull()

    private val MINI_CONSOLE_HTML = """
        <!doctype html>
        <html lang="en">
        <head>
        <meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
        <title>CallMind AI — Embedded Backend</title>
        <style>
          body{font-family:system-ui,-apple-system,sans-serif;max-width:720px;margin:0 auto;padding:20px;background:#f4f5f6;color:#1b1d20}
          .card{background:#fff;border:1px solid #dcdfe3;border-radius:12px;padding:16px;margin:12px 0}
          input,textarea,button{font:inherit;padding:10px;border-radius:8px;border:1px solid #dcdfe3;width:100%;box-sizing:border-box;margin:6px 0}
          button{background:#1d5b4c;color:#fff;border:0;font-weight:600;cursor:pointer}
          pre{background:#141619;color:#e7e9ec;padding:12px;border-radius:8px;overflow:auto;font-size:12px}
          .muted{color:#6a6f75;font-size:13px}
        </style>
        </head>
        <body>
        <h2>CallMind AI — On-Phone Backend</h2>
        <p class="muted">Running directly inside the Android phone. API key is shown in the app's Settings tab.</p>
        <div class="card">
          <input id="key" type="password" placeholder="API key (cm_...)" />
          <input id="to" type="tel" placeholder="+919876543210" />
          <textarea id="prompt" rows="3" placeholder="Goal for the AI call..."></textarea>
          <button onclick="dial()">Place AI Call</button>
          <button style="background:#1b1d20" onclick="refresh()">Load Status & Calls</button>
        </div>
        <pre id="out">Click "Load Status & Calls" after entering your API key.</pre>
        <script>
        const hdr = () => ({'content-type':'application/json','x-api-key':document.getElementById('key').value.trim()});
        async function refresh(){
          const [s,c,m] = await Promise.all([
            fetch('/v1/status',{headers:hdr()}).then(r=>r.json()),
            fetch('/v1/calls?limit=15',{headers:hdr()}).then(r=>r.json()),
            fetch('/v1/messages?limit=10',{headers:hdr()}).then(r=>r.json())
          ]);
          document.getElementById('out').textContent = JSON.stringify({status:s,calls:c.calls,messages:m.messages},null,2);
        }
        async function dial(){
          const r = await fetch('/v1/calls',{method:'POST',headers:hdr(),body:JSON.stringify({
            to:document.getElementById('to').value.trim(),ai:true,prompt:document.getElementById('prompt').value.trim()
          })});
          document.getElementById('out').textContent = JSON.stringify(await r.json(),null,2);
        }
        </script>
        </body></html>
    """.trimIndent()
}
