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
import com.callmind.ai.audio.CallRecorder
import com.callmind.ai.audio.MediaStream
import com.callmind.ai.telecom.CallCommandController
import com.callmind.ai.telecom.CallRegistry
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.time.Instant
import java.util.Base64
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
    private val activeRecorders = ConcurrentHashMap<String, CallRecorder>()
    private val mediaSockets = ConcurrentHashMap<String, EmbeddedWebSocket>()
    private val aiRequested = ConcurrentHashMap.newKeySet<String>()
    private val aiPrompts = ConcurrentHashMap<String, String>()
    private val aiVoices = ConcurrentHashMap<String, String>()
    private val autoAnswerScheduled = ConcurrentHashMap.newKeySet<String>()
    private val knowledgeLock = Any()

    @Volatile
    private var cachedKnowledgeDocs: List<KnowledgeDoc> = emptyList()

    @Volatile
    private var cachedKnowledge: KnowledgeExtractor.GroundedContext =
        KnowledgeExtractor.GroundedContext("", 0, 0, 0, truncated = false)

    @Volatile
    private var testAudioIo: LocalMicAudioIo? = null

    @Volatile
    private var testCallId: String? = null

    @Volatile
    private var testStartedAtMs: Long = 0L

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
        KnowledgeExtractor.initPdfBox(context.applicationContext)
        reloadKnowledgeCache()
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

    fun setDefaultLanguage(languageCode: String) {
        settingsStore.setDefaultLanguage(languageCode)
        notifyListeners()
    }

    fun setVoice(voice: String) {
        val cur = settingsStore.load()
        settingsStore.save(cur.copy(voice = voice.trim().ifBlank { AppSettings.DEFAULT_VOICE }))
        notifyListeners()
    }

    fun setCallRecordingEnabled(enabled: Boolean) {
        settingsStore.setCallRecordingEnabled(enabled)
        notifyListeners()
    }

    fun listRecordedCalls(limit: Int = 200): List<CallRecord> =
        db.listRecordedCalls(limit).filter { call ->
            val path = call.recordingPath
            !path.isNullOrBlank() && File(path).exists()
        }

    fun recordingsSummary(): Pair<Int, Long> {
        val calls = listRecordedCalls(500)
        val totalBytes = calls.sumOf { call ->
            call.recordingPath?.let { File(it).length() } ?: 0L
        }
        return calls.size to totalBytes
    }

    fun deleteRecording(callId: String) {
        val call = db.getCall(callId)
        call?.recordingPath?.let { runCatching { File(it).delete() } }
        db.updateCallRecording(callId, null, 0L)
        notifyListeners()
    }

    // ---- Zero-Latency Business Knowledge Base (ground memory) ----

    fun listKnowledgeDocs(): List<KnowledgeDoc> = cachedKnowledgeDocs

    fun getKnowledgeDoc(docId: String): KnowledgeDoc? = db.getKnowledgeDoc(docId)

    fun knowledgeContext(): KnowledgeExtractor.GroundedContext = cachedKnowledge

    fun knowledgeSummaryJson(): JSONObject {
        val ctx = cachedKnowledge
        return JSONObject()
            .put("count", cachedKnowledgeDocs.size)
            .put("enabledCount", ctx.enabledCount)
            .put("totalChars", ctx.totalChars)
            .put("totalTokens", ctx.totalTokens)
            .put("budgetTokens", KnowledgeExtractor.MAX_GROUND_TOKENS)
            .put("budgetChars", KnowledgeExtractor.MAX_GROUND_CHARS)
            .put("truncated", ctx.truncated)
    }

    fun addKnowledgeDocument(fileName: String, bytes: ByteArray, mimeType: String? = null): KnowledgeDoc {
        val cleanName = fileName.trim().ifBlank { "document.txt" }
        val extracted = KnowledgeExtractor.extract(cleanName, bytes, mimeType)
        val doc = KnowledgeDoc(
            id = "doc_${UUID.randomUUID().toString().take(12)}",
            name = cleanName,
            mimeType = mimeType?.takeIf { it.isNotBlank() },
            ext = extracted.ext,
            sizeBytes = bytes.size.toLong(),
            content = extracted.text,
            charCount = extracted.charCount,
            tokenCount = extracted.tokenCount,
            enabled = true,
            createdAt = Instant.now().toString(),
        )
        synchronized(knowledgeLock) {
            db.upsertKnowledgeDoc(doc)
            reloadKnowledgeCache()
        }
        notifyListeners()
        return doc.copy(content = "")
    }

    fun setKnowledgeDocEnabled(docId: String, enabled: Boolean): KnowledgeDoc? {
        val updated = synchronized(knowledgeLock) {
            if (!db.setKnowledgeDocEnabled(docId, enabled)) return null
            reloadKnowledgeCache()
            cachedKnowledgeDocs.firstOrNull { it.id == docId }
        }
        notifyListeners()
        return updated
    }

    fun deleteKnowledgeDoc(docId: String): Boolean {
        val deleted = synchronized(knowledgeLock) {
            val ok = db.deleteKnowledgeDoc(docId)
            if (ok) reloadKnowledgeCache()
            ok
        }
        if (deleted) notifyListeners()
        return deleted
    }

    private fun reloadKnowledgeCache() {
        val fullDocs = db.listKnowledgeDocs(includeContent = true)
        cachedKnowledge = KnowledgeExtractor.buildGroundedContext(fullDocs)
        cachedKnowledgeDocs = fullDocs.map { it.copy(content = "") }
        Log.i(
            TAG,
            "ground memory rebuilt: ${cachedKnowledge.enabledCount}/${fullDocs.size} docs, ~${cachedKnowledge.totalTokens} tokens" +
                if (cachedKnowledge.truncated) " (truncated)" else "",
        )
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
        db.getCall(callId)?.recordingPath?.let { runCatching { File(it).delete() } }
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

    fun activeTestStartedAtMs(): Long = testStartedAtMs

    fun isTestMicMuted(): Boolean = testAudioIo?.muted == true

    fun setTestMicMuted(muted: Boolean) {
        testAudioIo?.setMuted(muted)
        notifyListeners()
    }

    fun isTestSpeakerphone(): Boolean = testAudioIo?.speakerphone ?: true

    fun setTestSpeakerphone(enabled: Boolean) {
        testAudioIo?.setSpeakerphone(enabled)
        notifyListeners()
    }

    fun sendTestUserText(text: String): Boolean {
        val id = testCallId ?: return false
        return activeAgents[id]?.sendUserText(text) ?: false
    }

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

    // ---- No-SIM Test AI Session / In-App Voice Studio (Mic & Speaker) ----

    fun startTestAiSession(
        prompt: String? = null,
        directionMode: String = "incoming",
        onInputLevel: ((Float) -> Unit)? = null,
        onOutputLevel: ((Float) -> Unit)? = null,
        callback: (Boolean, String?, String?) -> Unit,
    ) {
        val ctx = appContext ?: return callback(false, null, "Backend not initialized")
        val cfg = settingsStore.load()
        if (!cfg.geminiConfigured) {
            callback(false, null, "Add your Gemini API key in Settings first")
            return
        }
        stopTestAiSession()

        val callId = "test_${UUID.randomUUID().toString().take(8)}"
        val now = Instant.now().toString()
        val groundKb = cachedKnowledge.text
        val isOutboundSim = directionMode == "outgoing"
        val effectivePrompt = if (isOutboundSim) {
            PromptBuilder.outgoingPrompt(
                cfg.ownerName,
                prompt?.trim().orEmpty(),
                cfg.outboundIntro,
                cfg.ownerAbout,
                groundKb,
                cfg.defaultLanguage,
            )
        } else {
            PromptBuilder.incomingPrompt(
                cfg.ownerName,
                cfg.ownerAbout,
                overridePrompt = prompt?.trim()?.takeIf { it.isNotEmpty() },
                knowledgeBase = groundKb,
                defaultLanguage = cfg.defaultLanguage,
            )
        }

        testCallId = callId
        testStartedAtMs = System.currentTimeMillis()
        db.upsertCall(
            CallRecord(
                id = callId,
                remoteNumber = if (isOutboundSim) "Voice Studio (Outbound)" else "Voice Studio (Inbound)",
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
        db.addEvent(callId, "test.started", mapOf("mode" to directionMode))
        updateLiveState(AgentLiveState(callId = callId, status = "connecting", audioStatus = "starting", isTestCall = true))

        lateinit var agent: GeminiLiveCallAgent
        val recorder = createRecorderIfEnabled(callId, cfg)
        val micIo = LocalMicAudioIo(
            context = ctx,
            onMicFrame = { frame ->
                recorder?.recordCaller(frame)
                agent.onCallerAudio(frame)
            },
            onError = { err ->
                updateLiveState(liveAgentState.copy(status = "error", audioStatus = "error", error = err))
                stopTestAiSession()
            },
            onInputLevel = onInputLevel,
            onOutputLevel = onOutputLevel,
        )
        val recordingSink = object : GeminiLiveCallAgent.AudioSink {
            override fun sendAudio(pcm16kFrame: ByteArray) {
                recorder?.recordAgent(pcm16kFrame)
                micIo.sendAudio(pcm16kFrame)
            }

            override fun clearPlayback() {
                recorder?.clearAgentQueue()
                micIo.clearPlayback()
            }
        }
        testAudioIo = micIo

        agent = GeminiLiveCallAgent(
            GeminiLiveCallAgent.Options(
                callId = callId,
                remoteNumber = if (isOutboundSim) "Voice Studio (Outbound)" else "Voice Studio (Inbound)",
                direction = if (isOutboundSim) "outgoing" else "test",
                apiKey = cfg.geminiApiKey,
                model = cfg.geminiModel,
                voice = cfg.voice,
                systemPrompt = effectivePrompt,
                ownerName = cfg.ownerName,
                defaultLanguage = cfg.defaultLanguage,
                maxDurationMinutes = cfg.maxCallMinutes,
                sink = recordingSink,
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
        testStartedAtMs = 0L
        testAudioIo?.stop()
        testAudioIo = null
        activeAgents.remove(callId)?.stop()
        finishRecorderAsync(callId)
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
        val groundKb = cachedKnowledge.text
        val systemPrompt = if (direction == "outgoing") {
            PromptBuilder.outgoingPrompt(
                cfg.ownerName,
                customPrompt.orEmpty(),
                cfg.outboundIntro,
                cfg.ownerAbout,
                groundKb,
                cfg.defaultLanguage,
            )
        } else {
            PromptBuilder.incomingPrompt(
                cfg.ownerName,
                cfg.ownerAbout,
                customPrompt,
                groundKb,
                cfg.defaultLanguage,
            )
        }

        val recorder = createRecorderIfEnabled(callId, cfg)
        val sink = object : GeminiLiveCallAgent.AudioSink {
            override fun sendAudio(pcm16kFrame: ByteArray) {
                recorder?.recordAgent(pcm16kFrame)
                mediaSockets[callId]?.sendBinary(pcm16kFrame)
            }

            override fun clearPlayback() {
                recorder?.clearAgentQueue()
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
                defaultLanguage = cfg.defaultLanguage,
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
        finishRecorderAsync(callId)
    }

    private fun createRecorderIfEnabled(callId: String, cfg: AppSettings): CallRecorder? {
        if (!cfg.callRecordingEnabled) return null
        val ctx = appContext ?: return null
        return runCatching {
            val dir = File(ctx.filesDir, "recordings")
            CallRecorder(dir, callId).also { rec ->
                activeRecorders.put(callId, rec)?.finish()
                db.addEvent(callId, "recording.started", emptyMap())
            }
        }.onFailure {
            Log.e(TAG, "could not start call recorder for $callId", it)
        }.getOrNull()
    }

    private fun finishRecorderAsync(callId: String) {
        val recorder = activeRecorders.remove(callId) ?: return
        ioWorker.execute {
            val saved = recorder.finish()
            if (saved != null) {
                db.updateCallRecording(callId, saved.file.absolutePath, saved.durationMs)
                db.addEvent(
                    callId,
                    "recording.saved",
                    mapOf("durationMs" to saved.durationMs.toString(), "bytes" to saved.sizeBytes.toString()),
                )
                Log.i(TAG, "saved recording ${saved.file.name} (${saved.durationMs} ms, ${saved.sizeBytes} bytes)")
                notifyListeners()
            }
        }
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
                                    activeRecorders[callId]?.recordCaller(frame.bytes)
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
                req.method == "GET" && req.path == "/v1/recordings" -> {
                    val arr = JSONArray().apply {
                        listRecordedCalls(100).forEach { call ->
                            val size = call.recordingPath?.let { File(it).length() } ?: 0L
                            put(
                                JSONObject()
                                    .put("callId", call.id)
                                    .put("remoteNumber", call.remoteNumber)
                                    .put("direction", call.direction)
                                    .put("durationMs", call.recordingDurationMs)
                                    .put("sizeBytes", size)
                                    .put("createdAt", call.createdAt),
                            )
                        }
                    }
                    EmbeddedHttpServer.HttpResponse.json(200, JSONObject().put("recordings", arr))
                }
                req.method == "GET" && req.path == "/v1/knowledge" -> {
                    val arr = JSONArray().apply { listKnowledgeDocs().forEach { put(it.toMetaJson()) } }
                    EmbeddedHttpServer.HttpResponse.json(
                        200,
                        JSONObject()
                            .put("docs", arr)
                            .put("summary", knowledgeSummaryJson()),
                    )
                }
                req.method == "POST" && req.path == "/v1/knowledge" -> handleUploadKnowledge(req)
                segments.size == 3 && segments[1] == "knowledge" -> handleKnowledgeItem(segments[2], req)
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
            val kb = cachedKnowledge
            val obj = JSONObject()
                .put("ok", true)
                .put("embedded", true)
                .put("geminiConfigured", cfg.geminiConfigured)
                .put("model", cfg.geminiModel)
                .put("autoAnswer", cfg.autoAnswer)
                .put("defaultLanguage", cfg.defaultLanguage)
                .put("defaultLanguageLabel", AppSettings.languageByCode(cfg.defaultLanguage).label)
                .put("audioStatus", audioStatus)
                .put("activeCalls", JSONArray().apply { CallRegistry.snapshot().forEach { put(it.callId) } })
                .put("aiStatus", liveAgentState.status)
                .put("aiCallId", liveAgentState.callId ?: JSONObject.NULL)
                .put("knowledgeDocsEnabled", kb.enabledCount)
                .put("knowledgeTokens", kb.totalTokens)
                .put("knowledgeBudgetTokens", KnowledgeExtractor.MAX_GROUND_TOKENS)
            return EmbeddedHttpServer.HttpResponse.json(200, obj)
        }

        private fun handleUploadKnowledge(req: EmbeddedHttpServer.HttpRequest): EmbeddedHttpServer.HttpResponse {
            val body = runCatching { JSONObject(req.body) }.getOrNull()
                ?: return EmbeddedHttpServer.HttpResponse.error(400, "INVALID_JSON", "invalid JSON")
            val name = body.optString("name").trim()
            if (name.isEmpty()) {
                return EmbeddedHttpServer.HttpResponse.error(400, "VALIDATION_ERROR", "`name` is required")
            }
            val mimeType = body.optString("mimeType").takeIf { it.isNotBlank() }
            val bytes = when {
                body.has("contentBase64") && !body.isNull("contentBase64") -> {
                    val raw = body.optString("contentBase64").substringAfter("base64,").trim()
                    runCatching { Base64.getDecoder().decode(raw) }.getOrNull()
                        ?: return EmbeddedHttpServer.HttpResponse.error(400, "INVALID_BASE64", "contentBase64 could not be decoded")
                }
                body.has("text") && !body.isNull("text") -> body.optString("text").toByteArray(Charsets.UTF_8)
                else -> return EmbeddedHttpServer.HttpResponse.error(400, "VALIDATION_ERROR", "`contentBase64` or `text` is required")
            }
            return try {
                val doc = addKnowledgeDocument(name, bytes, mimeType)
                EmbeddedHttpServer.HttpResponse.json(
                    201,
                    JSONObject()
                        .put("doc", doc.toMetaJson())
                        .put("summary", knowledgeSummaryJson()),
                )
            } catch (e: IllegalArgumentException) {
                EmbeddedHttpServer.HttpResponse.error(400, "UNSUPPORTED_DOCUMENT", e.message ?: "Could not parse document")
            } catch (e: Exception) {
                Log.e(TAG, "knowledge extraction failed for $name", e)
                EmbeddedHttpServer.HttpResponse.error(400, "EXTRACTION_FAILED", e.message ?: "Could not extract text")
            }
        }

        private fun handleKnowledgeItem(docId: String, req: EmbeddedHttpServer.HttpRequest): EmbeddedHttpServer.HttpResponse {
            return when (req.method) {
                "GET" -> {
                    val doc = getKnowledgeDoc(docId)
                        ?: return EmbeddedHttpServer.HttpResponse.error(404, "NOT_FOUND", "document not found")
                    EmbeddedHttpServer.HttpResponse.json(200, JSONObject().put("doc", doc.toFullJson()))
                }
                "PUT" -> {
                    val body = runCatching { JSONObject(req.body) }.getOrNull()
                        ?: return EmbeddedHttpServer.HttpResponse.error(400, "INVALID_JSON", "invalid JSON")
                    if (!body.has("enabled")) {
                        return EmbeddedHttpServer.HttpResponse.error(400, "VALIDATION_ERROR", "`enabled` boolean is required")
                    }
                    val updated = setKnowledgeDocEnabled(docId, body.optBoolean("enabled"))
                        ?: return EmbeddedHttpServer.HttpResponse.error(404, "NOT_FOUND", "document not found")
                    EmbeddedHttpServer.HttpResponse.json(
                        200,
                        JSONObject()
                            .put("doc", updated.toMetaJson())
                            .put("summary", knowledgeSummaryJson()),
                    )
                }
                "DELETE" -> {
                    if (!deleteKnowledgeDoc(docId)) {
                        return EmbeddedHttpServer.HttpResponse.error(404, "NOT_FOUND", "document not found")
                    }
                    EmbeddedHttpServer.HttpResponse.json(
                        200,
                        JSONObject()
                            .put("deleted", true)
                            .put("summary", knowledgeSummaryJson()),
                    )
                }
                else -> EmbeddedHttpServer.HttpResponse.error(404, "NOT_FOUND", "route not found")
            }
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
                defaultLanguage = if (body.has("defaultLanguage")) {
                    AppSettings.languageByCode(body.optString("defaultLanguage")).code
                } else {
                    cur.defaultLanguage
                },
                ownerName = if (body.has("ownerName")) body.optString("ownerName") else cur.ownerName,
                ownerAbout = if (body.has("ownerAbout")) body.optString("ownerAbout") else cur.ownerAbout,
                autoAnswer = if (body.has("autoAnswer")) body.optBoolean("autoAnswer") else cur.autoAnswer,
                outboundIntro = if (body.has("outboundIntro")) body.optString("outboundIntro") else cur.outboundIntro,
                preferredPhoneAccountId = if (body.has("preferredPhoneAccountId")) body.optString("preferredPhoneAccountId") else cur.preferredPhoneAccountId,
                callRecordingEnabled = if (body.has("callRecordingEnabled")) body.optBoolean("callRecordingEnabled") else cur.callRecordingEnabled,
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
        <title>CallMind AI — Studio Console</title>
        <style>
          :root{--bg:#0b1020;--card:#131a30;--card2:#1a2340;--border:#27325a;--ink:#f8fafc;--muted:#9aa7d6;--accent:#4f46e5;--cyan:#06b6d4;--ok:#10b981;--bad:#f43f5e;--warn:#f59e0b}
          *{box-sizing:border-box}
          body{margin:0;font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif;background:radial-gradient(circle at top right,#1f2358 0%,var(--bg) 52%);color:var(--ink);min-height:100vh}
          .wrap{max-width:960px;margin:0 auto;padding:20px 16px 48px}
          .hero{background:linear-gradient(135deg,#251d68,#121a36 65%,#0e2c44);border:1px solid var(--border);border-radius:18px;padding:20px;box-shadow:0 16px 40px rgba(0,0,0,.35)}
          .row{display:flex;align-items:center;gap:12px;flex-wrap:wrap}
          .grow{flex:1;min-width:180px}
          h1{margin:0;font-size:21px;letter-spacing:-.02em}
          h2{margin:0 0 4px;font-size:16px}
          .sub{color:var(--muted);font-size:13px;margin:2px 0 0}
          .tiles{display:grid;grid-template-columns:repeat(auto-fit,minmax(150px,1fr));gap:10px;margin-top:16px}
          .tile{background:rgba(255,255,255,.06);border:1px solid rgba(255,255,255,.08);border-radius:12px;padding:10px 12px}
          .tile small{display:block;font-size:10px;letter-spacing:.08em;color:var(--muted);text-transform:uppercase}
          .tile strong{display:block;margin-top:3px;font-size:14px}
          .card{background:var(--card);border:1px solid var(--border);border-radius:16px;padding:18px;margin-top:16px}
          .badge{display:inline-block;padding:3px 9px;border-radius:999px;font-size:10px;font-weight:700;letter-spacing:.06em;text-transform:uppercase;background:rgba(6,182,212,.15);color:#67e8f9;border:1px solid rgba(6,182,212,.3)}
          input,textarea,select{width:100%;padding:10px 12px;border-radius:10px;border:1px solid var(--border);background:var(--bg);color:var(--ink);font:inherit;font-size:14px;outline:none}
          input:focus,textarea:focus,select:focus{border-color:var(--cyan)}
          label{display:block;font-size:11px;font-weight:700;letter-spacing:.06em;color:var(--muted);text-transform:uppercase;margin:12px 0 5px}
          .btn{display:inline-flex;align-items:center;justify-content:center;gap:6px;padding:10px 16px;border-radius:10px;border:0;font:inherit;font-size:13px;font-weight:600;cursor:pointer;color:#fff;background:linear-gradient(135deg,var(--accent),var(--cyan))}
          .btn.sec{background:var(--card2);border:1px solid var(--border);color:var(--ink)}
          .btn.bad{background:rgba(244,63,94,.16);border:1px solid rgba(244,63,94,.35);color:#fda4af}
          .btn:disabled{opacity:.5;cursor:not-allowed}
          .drop{margin-top:12px;border:1.5px dashed #3d4f8a;border-radius:14px;padding:22px;text-align:center;background:rgba(79,70,229,.07);transition:.15s;cursor:pointer}
          .drop.drag{border-color:var(--cyan);background:rgba(6,182,212,.14)}
          .meter{height:8px;background:var(--bg);border-radius:999px;overflow:hidden;margin:10px 0 6px;border:1px solid var(--border)}
          .meter > i{display:block;height:100%;width:0;background:linear-gradient(90deg,var(--accent),var(--cyan));transition:width .25s}
          .doc{display:flex;align-items:center;gap:12px;background:var(--card2);border:1px solid var(--border);border-radius:12px;padding:12px;margin-top:10px;flex-wrap:wrap}
          .ext{min-width:46px;text-align:center;padding:6px 8px;border-radius:8px;font-size:11px;font-weight:800;background:rgba(79,70,229,.25);color:#c7d2fe}
          .doc-meta{color:var(--muted);font-size:12px;margin-top:2px}
          .toast{margin-top:10px;padding:10px 12px;border-radius:10px;font-size:13px;display:none}
          .toast.ok{display:block;background:rgba(16,185,129,.16);border:1px solid rgba(16,185,129,.35);color:#6ee7b7}
          .toast.err{display:block;background:rgba(244,63,94,.16);border:1px solid rgba(244,63,94,.35);color:#fda4af}
          .tabs{display:flex;gap:8px;margin-bottom:10px;flex-wrap:wrap}
          .tab{padding:7px 14px;border-radius:999px;background:var(--card2);border:1px solid var(--border);color:var(--muted);cursor:pointer;font-size:12px;font-weight:600}
          .tab.active{background:var(--accent);color:#fff;border-color:var(--accent)}
          pre{background:#060913;border:1px solid var(--border);color:#cbd5e1;padding:12px;border-radius:10px;overflow:auto;font-size:12px;max-height:320px;white-space:pre-wrap;word-break:break-word}
          .modal{position:fixed;inset:0;background:rgba(2,6,23,.78);display:none;align-items:center;justify-content:center;padding:16px;z-index:50}
          .modal.open{display:flex}
          .modal-box{width:min(760px,100%);max-height:85vh;background:var(--card);border:1px solid var(--border);border-radius:16px;padding:18px;display:flex;flex-direction:column}
          .modal-box pre{flex:1;max-height:none;margin:10px 0 0}
          .grid2{display:grid;grid-template-columns:repeat(auto-fit,minmax(280px,1fr));gap:16px}
        </style>
        </head>
        <body>
        <div class="wrap">
          <div class="hero">
            <div class="row">
              <div class="grow">
                <h1>CallMind AI Studio Console</h1>
                <p class="sub">Embedded on-phone backend · Zero-latency grounded memory & live call control</p>
              </div>
              <div class="row">
                <input id="key" type="password" placeholder="API key (cm_...)" style="width:220px" />
                <button class="btn sec" onclick="refreshAll()">Connect</button>
              </div>
            </div>
            <div class="tiles">
              <div class="tile"><small>Audio Helper</small><strong id="tAudio">—</strong></div>
              <div class="tile"><small>Gemini Model</small><strong id="tModel">—</strong></div>
              <div class="tile"><small>Ground Memory</small><strong id="tKb">—</strong></div>
              <div class="tile"><small>Active Calls</small><strong id="tCalls">—</strong></div>
            </div>
          </div>

          <div class="card">
            <div class="row" style="gap:8px">
              <h2>Multilingual Auto-Detection & Code-Switching</h2>
              <span class="badge">Live Speech</span>
            </div>
            <p class="sub">The AI assistant will greet and converse in this language, while smoothly adapting if the caller speaks another language (Hindi, English, Hinglish, Maithili, Spanish, French, German, Japanese, etc.).</p>
            <div class="row" style="margin-top:12px">
              <div class="grow">
                <select id="langSelect">
                  <option value="auto">Auto-Detect (Dynamically Matches Caller's Language)</option>
                  <option value="hi">Hindi (हिंदी)</option>
                  <option value="en">English (US / International)</option>
                  <option value="mai">Maithili (मैथिली)</option>
                  <option value="es">Spanish (Español)</option>
                  <option value="fr">French (Français)</option>
                  <option value="de">German (Deutsch)</option>
                  <option value="ja">Japanese (日本語)</option>
                  <option value="zh">Mandarin Chinese (中文)</option>
                  <option value="ar">Arabic (العربية)</option>
                  <option value="pt">Portuguese (Português)</option>
                  <option value="ru">Russian (Русский)</option>
                  <option value="it">Italian (Italiano)</option>
                  <option value="ko">Korean (한국어)</option>
                  <option value="bn">Bengali (বাংলা)</option>
                  <option value="mr">Marathi (मराठी)</option>
                </select>
              </div>
              <button class="btn" onclick="saveLanguage()">Save Language</button>
            </div>
            <div id="langToast" class="toast"></div>
          </div>

          <div class="card">
            <div class="row">
              <div class="grow">
                <div class="row" style="gap:8px">
                  <h2>Business Knowledge Base</h2>
                  <span class="badge">Zero-Latency Grounding</span>
                </div>
                <p class="sub">Upload business documents (.pdf, .docx, .txt, .md, .csv, .json). Text is extracted, tokenized, and injected directly into Gemini Live's system context.</p>
              </div>
            </div>
            <div class="meter"><i id="kbBar"></i></div>
            <div class="row" style="justify-content:space-between;font-size:12px;color:var(--muted)">
              <span id="kbStats">Connect with your API key to load grounded documents.</span>
              <span id="kbBudget">Budget: 60,000 tokens</span>
            </div>
            <div id="dropZone" class="drop" onclick="document.getElementById('fileInput').click()">
              <strong>Drop documents here or click to browse</strong>
              <div class="sub">.pdf · .docx · .txt · .md · .csv · .json (max 10 MB per file)</div>
              <input id="fileInput" type="file" multiple accept=".pdf,.docx,.txt,.md,.csv,.json,application/pdf,application/vnd.openxmlformats-officedocument.wordprocessingml.document,text/plain,text/markdown,text/csv,application/json" style="display:none" />
            </div>
            <div id="kbToast" class="toast"></div>
            <div id="kbList"></div>
          </div>

          <div class="grid2">
            <div class="card">
              <h2>Place AI Call</h2>
              <p class="sub">Dials via your phone's SIM using the grounded knowledge base above.</p>
              <label for="to">Phone Number</label>
              <input id="to" type="tel" placeholder="+919876543210" />
              <label for="prompt">AI Call Goal</label>
              <textarea id="prompt" rows="3" placeholder="e.g., Follow up on quote and answer pricing questions from our knowledge base."></textarea>
              <div class="row" style="margin-top:12px">
                <button class="btn" onclick="dial()">Start AI Call</button>
              </div>
              <div id="dialToast" class="toast"></div>
            </div>

            <div class="card">
              <h2>Live Inspector</h2>
              <div class="tabs">
                <button class="tab active" onclick="showTab('status',this)">Status</button>
                <button class="tab" onclick="showTab('calls',this)">Calls</button>
                <button class="tab" onclick="showTab('messages',this)">Messages</button>
                <button class="tab" onclick="showTab('recordings',this)">Recordings</button>
              </div>
              <pre id="out">Enter your API key from the app's Config tab and click Connect.</pre>
            </div>
          </div>
        </div>

        <div id="previewModal" class="modal" onclick="if(event.target===this)closePreview()">
          <div class="modal-box">
            <div class="row">
              <div class="grow">
                <h2 id="previewTitle">Document</h2>
                <div id="previewMeta" class="sub"></div>
              </div>
              <button class="btn sec" onclick="closePreview()">Close</button>
            </div>
            <pre id="previewBody"></pre>
          </div>
        </div>

        <script>
        const keyEl = document.getElementById('key');
        keyEl.value = localStorage.getItem('cm_api_key') || '';
        keyEl.addEventListener('change', () => localStorage.setItem('cm_api_key', keyEl.value.trim()));
        let cacheData = {};
        let curTab = 'status';
        const hdr = () => ({'content-type':'application/json','x-api-key':keyEl.value.trim()});
        const fmtSize = b => b < 1024 ? b+' B' : b < 1048576 ? (b/1024).toFixed(1)+' KB' : (b/1048576).toFixed(1)+' MB';
        const esc = s => String(s ?? '').replace(/[&<>"']/g, m => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[m]));
        function toast(id, msg, ok){
          const el = document.getElementById(id);
          el.textContent = msg;
          el.className = 'toast ' + (ok ? 'ok' : 'err');
        }
        async function api(url, opts={}){
          const r = await fetch(url, {...opts, headers:{...hdr(), ...(opts.headers||{})}});
          const text = await r.text();
          let data = {};
          try{ data = text ? JSON.parse(text) : {}; }catch{ data = {raw:text}; }
          if(!r.ok) throw new Error(data?.error?.message || ('HTTP ' + r.status));
          return data;
        }
        async function refreshAll(){
          localStorage.setItem('cm_api_key', keyEl.value.trim());
          try{
            const [s, c, m, rec, kb] = await Promise.all([
              api('/v1/status'),
              api('/v1/calls?limit=20'),
              api('/v1/messages?limit=15'),
              api('/v1/recordings'),
              api('/v1/knowledge')
            ]);
            cacheData = {status:s, calls:c.calls, messages:m.messages, recordings:rec.recordings};
            document.getElementById('tAudio').textContent = s.audioStatus || 'unknown';
            document.getElementById('tModel').textContent = s.model || '—';
            document.getElementById('tCalls').textContent = (s.activeCalls||[]).length;
            if(s.defaultLanguage) document.getElementById('langSelect').value = s.defaultLanguage;
            renderKnowledge(kb.docs || [], kb.summary || {});
            renderInspector();
          }catch(e){
            toast('kbToast', 'Connection failed: ' + e.message, false);
          }
        }
        function renderKnowledge(docs, sum){
          const used = sum.totalTokens || 0;
          const budget = sum.budgetTokens || 60000;
          const pct = Math.min(100, Math.round((used / Math.max(1, budget)) * 100));
          document.getElementById('kbBar').style.width = pct + '%';
          document.getElementById('tKb').textContent = (sum.enabledCount||0) + ' docs · ~' + used.toLocaleString() + ' tok';
          document.getElementById('kbStats').textContent =
            (sum.enabledCount||0) + ' of ' + (sum.count||0) + ' active · ~' + used.toLocaleString() + ' tokens (' + (sum.totalChars||0).toLocaleString() + ' chars)' + (sum.truncated ? ' · truncated at cap' : '');
          document.getElementById('kbBudget').textContent = 'Budget: ' + budget.toLocaleString() + ' tokens (' + pct + '%)';
          const list = document.getElementById('kbList');
          if(!docs.length){
            list.innerHTML = '<p class="sub" style="margin-top:12px">No business documents uploaded yet.</p>';
            return;
          }
          list.innerHTML = '';
          docs.forEach(d => {
            const row = document.createElement('div');
            row.className = 'doc';
            row.innerHTML =
              '<div class="ext">' + esc(d.ext) + '</div>' +
              '<div class="grow">' +
                '<div style="font-weight:600;word-break:break-word">' + esc(d.name) + '</div>' +
                '<div class="doc-meta">' + fmtSize(d.sizeBytes) + ' · ' + (d.charCount||0).toLocaleString() + ' chars · ~' + (d.tokenCount||0).toLocaleString() + ' tokens · ' + (d.enabled ? 'Grounded' : 'Paused') + '</div>' +
              '</div>';
            const actions = document.createElement('div');
            actions.className = 'row';
            actions.style.gap = '8px';
            const tBtn = document.createElement('button');
            tBtn.className = 'btn sec';
            tBtn.textContent = d.enabled ? 'Pause' : 'Enable';
            tBtn.onclick = () => toggleDoc(d.id, !d.enabled);
            const pBtn = document.createElement('button');
            pBtn.className = 'btn sec';
            pBtn.textContent = 'Preview';
            pBtn.onclick = () => previewDoc(d.id);
            const delBtn = document.createElement('button');
            delBtn.className = 'btn bad';
            delBtn.textContent = 'Delete';
            delBtn.onclick = () => deleteDoc(d.id, d.name);
            actions.append(tBtn, pBtn, delBtn);
            row.appendChild(actions);
            list.appendChild(row);
          });
        }
        async function uploadFiles(files){
          if(!files || !files.length) return;
          if(!keyEl.value.trim()){ toast('kbToast','Enter your API key first.',false); return; }
          let okCount = 0;
          for(const file of files){
            try{
              toast('kbToast', 'Extracting & tokenizing ' + file.name + '...', true);
              const b64 = await new Promise((res, rej) => {
                const fr = new FileReader();
                fr.onload = () => res(String(fr.result || '').split('base64,')[1] || '');
                fr.onerror = () => rej(new Error('Could not read file'));
                fr.readAsDataURL(file);
              });
              const resp = await api('/v1/knowledge', {
                method:'POST',
                body:JSON.stringify({name:file.name, mimeType:file.type || '', contentBase64:b64})
              });
              okCount++;
              toast('kbToast', 'Added ' + resp.doc.name + ' (~' + resp.doc.tokenCount.toLocaleString() + ' tokens in ground memory)', true);
            }catch(e){
              toast('kbToast', file.name + ': ' + e.message, false);
            }
          }
          if(okCount > 0) await refreshAll();
        }
        async function toggleDoc(id, enabled){
          try{
            await api('/v1/knowledge/' + encodeURIComponent(id), {method:'PUT', body:JSON.stringify({enabled})});
            await refreshAll();
          }catch(e){ toast('kbToast', e.message, false); }
        }
        async function deleteDoc(id, name){
          if(!confirm('Remove "' + name + '" from ground memory?')) return;
          try{
            await api('/v1/knowledge/' + encodeURIComponent(id), {method:'DELETE'});
            toast('kbToast', 'Removed ' + name, true);
            await refreshAll();
          }catch(e){ toast('kbToast', e.message, false); }
        }
        async function previewDoc(id){
          try{
            const data = await api('/v1/knowledge/' + encodeURIComponent(id));
            const d = data.doc;
            document.getElementById('previewTitle').textContent = d.name;
            document.getElementById('previewMeta').textContent =
              d.ext.toUpperCase() + ' · ' + fmtSize(d.sizeBytes) + ' · ' + (d.charCount||0).toLocaleString() + ' chars · ~' + (d.tokenCount||0).toLocaleString() + ' tokens';
            document.getElementById('previewBody').textContent = d.content || '';
            document.getElementById('previewModal').classList.add('open');
          }catch(e){ toast('kbToast', e.message, false); }
        }
        function closePreview(){ document.getElementById('previewModal').classList.remove('open'); }
        async function saveLanguage(){
          try{
            const code = document.getElementById('langSelect').value;
            const resp = await api('/v1/settings', {method:'PUT', body:JSON.stringify({defaultLanguage:code})});
            toast('langToast', 'Starting language saved: ' + (resp.settings?.defaultLanguageLabel || code), true);
            await refreshAll();
          }catch(e){ toast('langToast', e.message, false); }
        }
        async function dial(){
          try{
            const data = await api('/v1/calls', {
              method:'POST',
              body:JSON.stringify({to:document.getElementById('to').value.trim(), ai:true, prompt:document.getElementById('prompt').value.trim()})
            });
            toast('dialToast', 'Call queued: ' + (data.call?.id || 'ok'), true);
            await refreshAll();
          }catch(e){ toast('dialToast', e.message, false); }
        }
        function showTab(tab, el){
          curTab = tab;
          document.querySelectorAll('.tab').forEach(t => t.classList.remove('active'));
          el.classList.add('active');
          renderInspector();
        }
        function renderInspector(){
          document.getElementById('out').textContent = JSON.stringify(cacheData[curTab] ?? {}, null, 2);
        }
        const dropZone = document.getElementById('dropZone');
        const fileInput = document.getElementById('fileInput');
        fileInput.addEventListener('change', () => { uploadFiles(fileInput.files); fileInput.value = ''; });
        ['dragenter','dragover'].forEach(ev => dropZone.addEventListener(ev, e => { e.preventDefault(); dropZone.classList.add('drag'); }));
        ['dragleave','drop'].forEach(ev => dropZone.addEventListener(ev, e => { e.preventDefault(); dropZone.classList.remove('drag'); }));
        dropZone.addEventListener('drop', e => uploadFiles(e.dataTransfer.files));
        if(keyEl.value.trim()) refreshAll();
        </script>
        </body></html>
    """.trimIndent()
}
