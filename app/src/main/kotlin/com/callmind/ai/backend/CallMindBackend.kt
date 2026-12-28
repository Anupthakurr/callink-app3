package com.callmind.ai.backend

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.telecom.Call
import android.telecom.DisconnectCause
import android.util.Log
import com.callmind.ai.BuildConfig
import com.callmind.ai.agent.GeminiLiveCallAgent
import com.callmind.ai.agent.GeminiLiveProtocol
import com.callmind.ai.agent.LocalMicAudioIo
import com.callmind.ai.audio.CallAudioBridge
import com.callmind.ai.audio.CallRecorder
import com.callmind.ai.audio.LocalMediaChannel
import com.callmind.ai.audio.MediaStream
import com.callmind.ai.security.AppSecurity
import com.callmind.ai.telecom.CallCommandController
import com.callmind.ai.telecom.CallNotificationManager
import com.callmind.ai.telecom.CallRegistry
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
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

    private val activeAgents = ConcurrentHashMap<String, GeminiLiveCallAgent>()
    private val activeRecorders = ConcurrentHashMap<String, CallRecorder>()
    private val mediaSockets = ConcurrentHashMap<String, EmbeddedWebSocket>()
    private val localMediaConns = ConcurrentHashMap<String, LocalMediaChannel.Connection>()
    private val aiRequested = ConcurrentHashMap.newKeySet<String>()
    private val aiPrompts = ConcurrentHashMap<String, String>()
    private val aiSystemPromptOverrides = ConcurrentHashMap<String, String>()
    private val aiVoices = ConcurrentHashMap<String, String>()
    private val autoAnswerScheduled = ConcurrentHashMap.newKeySet<String>()
    private val audioProcessingRequested = ConcurrentHashMap.newKeySet<String>()
    private val missedNotified = ConcurrentHashMap.newKeySet<String>()
    private val wakeLockRefs = ConcurrentHashMap.newKeySet<String>()
    private val lastCallStates = ConcurrentHashMap<String, Int>()
    private val knowledgeLock = Any()

    private var callWakeLock: PowerManager.WakeLock? = null
    private var callWifiLock: WifiManager.WifiLock? = null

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
    private var cachedSalesDocs: List<KnowledgeDoc> = emptyList()

    @Volatile
    private var cachedSalesKnowledge: KnowledgeExtractor.GroundedContext =
        KnowledgeExtractor.GroundedContext("", 0, 0, 0, truncated = false)

    @Volatile
    var onSalesCallFinished: ((callId: String, wasAnswered: Boolean, causeLabel: String, outcome: String?, summary: String?) -> Unit)? = null

    @Volatile
    var liveAgentState: AgentLiveState = AgentLiveState()
        private set

    fun initialize(context: Context) {
        synchronized(lock) {
            if (appContext != null) return
            val ctx = context.applicationContext
            if (!BuildConfig.DEBUG && AppSecurity.check(ctx).tampered) {
                return
            }
            appContext = ctx
            db = CallDatabase(ctx)
            settingsStore = SettingsStore(ctx)
            controller = CallCommandController(ctx)
        }
        KnowledgeExtractor.initPdfBox(context.applicationContext)
        cleanupOrphanedMixFiles(context.applicationContext)
        reloadKnowledgeCache()
        reloadSalesKnowledgeCache()
        startInternalMediaServer()
        CallAudioBridge.onStatusChanged = { _, _ -> notifyListeners() }
        CallAudioBridge.initialize(context.applicationContext)
        com.callmind.ai.sales.SalesQueueManager.initialize(context.applicationContext)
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

    // ---- Sales Scheme Docs & Queue DB Accessors ----

    fun listSalesLeads(): List<com.callmind.ai.sales.SalesLead> = db.listSalesLeads()

    fun insertSalesLeads(leads: List<com.callmind.ai.sales.SalesLead>) = db.insertSalesLeads(leads)

    fun nextSalesLeadPosition(): Int = db.nextSalesLeadPosition()

    fun updateSalesLead(
        leadId: String,
        status: String,
        callId: String? = null,
        summary: String? = null,
        incrementAttempts: Boolean = false,
    ) = db.updateSalesLead(leadId, status, callId, summary, incrementAttempts)

    fun deleteSalesLead(leadId: String) = db.deleteSalesLead(leadId)

    fun clearSalesLeads() = db.clearSalesLeads()

    fun listSalesSchemeDocs(): List<KnowledgeDoc> = cachedSalesDocs

    fun salesSchemeContext(includeGlobalKb: Boolean = false): String {
        val salesText = cachedSalesKnowledge.text
        if (!includeGlobalKb || cachedKnowledge.text.isBlank()) return salesText
        if (salesText.isBlank()) return cachedKnowledge.text
        return "$salesText\n\n${cachedKnowledge.text}"
    }

    fun addSalesSchemeDocument(fileName: String, bytes: ByteArray, mimeType: String? = null): KnowledgeDoc {
        val cleanName = fileName.trim().ifBlank { "scheme.txt" }
        val extracted = KnowledgeExtractor.extract(cleanName, bytes, mimeType)
        val doc = KnowledgeDoc(
            id = "sdoc_${UUID.randomUUID().toString().take(12)}",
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
            db.upsertSalesSchemeDoc(doc)
            reloadSalesKnowledgeCache()
        }
        notifyListeners()
        return doc.copy(content = "")
    }

    fun deleteSalesSchemeDoc(docId: String): Boolean {
        val deleted = synchronized(knowledgeLock) {
            val ok = db.deleteSalesSchemeDoc(docId)
            if (ok) reloadSalesKnowledgeCache()
            ok
        }
        if (deleted) notifyListeners()
        return deleted
    }

    private fun reloadSalesKnowledgeCache() {
        val fullDocs = db.listSalesSchemeDocs(includeContent = true)
        cachedSalesKnowledge = KnowledgeExtractor.buildGroundedContext(fullDocs)
        cachedSalesDocs = fullDocs.map { it.copy(content = "") }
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

    fun internalToken(): String = if (::settingsStore.isInitialized) settingsStore.load().internalToken else ""

    fun internalMediaUrl(callId: String): String? {
        val port = internalMediaServer?.actualPort ?: return null
        if (port <= 0) return null
        return "ws://127.0.0.1:$port/v1/device-media?callId=$callId"
    }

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
        systemPromptOverride: String? = null,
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
            acquireCallLocks(callId)
            record.prompt?.let { aiPrompts[callId] = it }
            systemPromptOverride?.trim()?.takeIf { it.isNotEmpty() }?.let { aiSystemPromptOverrides[callId] = it }
            record.voice?.let { aiVoices[callId] = it }
            updateLiveState(AgentLiveState(callId = callId, status = "waiting", audioStatus = "idle"))
        }

        val targetAccountId = phoneAccountId?.trim()?.takeIf { it.isNotEmpty() } ?: cfg.preferredPhoneAccountId
        controller.dial(callId, cleanNumber, useAi, record.prompt, record.voice, targetAccountId) { result ->
            if (!result.ok) {
                aiRequested.remove(callId)
                releaseCallLocks(callId)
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
        acquireCallLocks(callId)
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
        audioProcessingRequested.remove(callId)
        activeAgents.remove(callId)?.stop()
        CallAudioBridge.stopCallAudio(callId)
        localMediaConns.remove(callId)?.close()
        mediaSockets.remove(callId)?.close()
        controller.exitAudioProcessing(callId)
        releaseCallLocks(callId)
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
        val prevState = lastCallStates.put(callId, state)
        if (prevState == state) {
            return
        }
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
            acquireCallLocks(callId)
            db.addEvent(callId, "ai.auto_answer_scheduled", mapOf("delayMs" to delayMs.toString()))
            mainHandler.postDelayed({
                val current = CallRegistry.get(callId)
                if (current != null && CallRegistry.androidState(current) == Call.STATE_RINGING && settingsStore.load().autoAnswer) {
                    answerWithAi(callId)
                } else {
                    releaseCallLocks(callId)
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
        val record = db.getCall(callId)
        val wasAnswered = !record?.answeredAt.isNullOrBlank()
        val wasRejected = CallRegistry.wasRejected(callId) || code == DisconnectCause.REJECTED
        val event = if (wasRejected) {
            "call.rejected"
        } else {
            "call.disconnected"
        }
        val direction = call.details?.callDirection
            ?: if (record?.direction == "incoming") Call.Details.DIRECTION_INCOMING else Call.Details.DIRECTION_UNKNOWN
        if (
            missedNotified.add(callId) &&
            CallNotificationManager.isMissedCall(direction, wasAnswered, wasRejected, code)
        ) {
            appContext?.let { ctx ->
                CallNotificationManager.showMissedCall(ctx, callId, call, record?.remoteNumber)
            }
        }
        val savedMsg = db.getMessage(callId)
        db.updateCallState(
            callId = callId,
            state = "disconnected",
            disconnectCause = causeLabel,
            endedAt = Instant.now().toString(),
        )
        db.addEvent(callId, event, mapOf("disconnectCause" to causeLabel))
        cleanupCall(callId)
        lastCallStates.remove(callId)
        onSalesCallFinished?.invoke(callId, wasAnswered, causeLabel, savedMsg?.outcome, savedMsg?.reason)
        notifyListeners()
    }

    private fun startAiForActiveCall(callId: String) {
        if (!audioProcessingRequested.add(callId)) return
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
        acquireCallLocks(callId)

        val record = db.getCall(callId)
        val direction = record?.direction ?: "incoming"
        val number = record?.remoteNumber ?: "Unknown"
        val customPrompt = aiPrompts[callId] ?: record?.prompt
        val voice = aiVoices[callId] ?: record?.voice ?: cfg.voice
        val groundKb = cachedKnowledge.text
        val overrideSys = aiSystemPromptOverrides[callId]
        val systemPrompt = when {
            !overrideSys.isNullOrBlank() -> overrideSys
            direction == "outgoing" -> PromptBuilder.outgoingPrompt(
                cfg.ownerName,
                customPrompt.orEmpty(),
                cfg.outboundIntro,
                cfg.ownerAbout,
                groundKb,
                cfg.defaultLanguage,
            )
            else -> PromptBuilder.incomingPrompt(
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
                val uds = localMediaConns[callId]
                if (uds != null) {
                    uds.sendFrame(LocalMediaChannel.TYPE_AGENT_PCM, pcm16kFrame)
                } else {
                    mediaSockets[callId]?.sendBinary(pcm16kFrame)
                }
            }

            override fun clearPlayback() {
                recorder?.clearAgentQueue()
                val uds = localMediaConns[callId]
                if (uds != null) {
                    uds.sendControl(MediaStream.clearMessage())
                } else {
                    mediaSockets[callId]?.sendText(MediaStream.clearMessage())
                }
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
                onDebugEvent = { event, payload ->
                    db.addEvent(callId, event, payload)
                },
            ),
        )
        activeAgents[callId] = agent
        updateLiveState(AgentLiveState(callId = callId, status = "connecting", audioStatus = "starting", isTestCall = false))
        agent.start()

        // Start shell-UID call audio capture/injection (prefers Binder socketpair FD via MediaPipeProvider,
        // falls back to loopback WS).
        val providerAuthority = appContext?.let { "${it.packageName}.mediapipe" }
        CallAudioBridge.startCallAudio(callId, providerAuthority) { error ->
            db.addEvent(callId, "audio.error", mapOf("error" to error))
            updateLiveState(liveAgentState.copy(callId = callId, audioStatus = "error", error = error))
            notifyListeners()
        }

        // If shell audio socket already connected before agent started, mark live immediately.
        if (localMediaConns.containsKey(callId) || mediaSockets.containsKey(callId)) {
            updateLiveState(liveAgentState.copy(audioStatus = "live"))
            agent.markAudioLive()
        }
    }

    private fun cleanupCall(callId: String) {
        autoAnswerScheduled.remove(callId)
        val hadAudio = audioProcessingRequested.remove(callId) ||
            aiRequested.contains(callId) ||
            mediaSockets.containsKey(callId) ||
            activeAgents.containsKey(callId)
        aiRequested.remove(callId)
        aiPrompts.remove(callId)
        aiSystemPromptOverrides.remove(callId)
        aiVoices.remove(callId)
        if (hadAudio) {
            CallAudioBridge.stopCallAudio(callId)
        }
        localMediaConns.remove(callId)?.close()
        mediaSockets.remove(callId)?.close()
        activeAgents.remove(callId)?.stop()
        finishRecorderAsync(callId)
        releaseCallLocks(callId)
    }

    /** Keeps CPU and Wi-Fi awake while ringing/answering and during active AI calls (screen off). */
    private fun acquireCallLocks(callId: String) {
        val ctx = appContext ?: return
        synchronized(lock) {
            wakeLockRefs.add(callId)
            val maxMs = ((settingsStore.load().maxCallMinutes + 2).coerceIn(5, 35)) * 60_000L
            if (callWakeLock == null) {
                val pm = ctx.getSystemService(PowerManager::class.java)
                callWakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GoCallAI:AiCall")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (callWakeLock?.isHeld != true) {
                runCatching { callWakeLock?.acquire(maxMs) }
                    .onFailure { Log.w(TAG, "could not acquire wake lock", it) }
            }
            if (callWifiLock == null) {
                val wm = ctx.getSystemService(WifiManager::class.java)
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                callWifiLock = wm?.createWifiLock(mode, "GoCallAI:AiCallWifi")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (callWifiLock?.isHeld != true) {
                runCatching { callWifiLock?.acquire() }
                    .onFailure { Log.w(TAG, "could not acquire wifi lock", it) }
            }
        }
    }

    private fun releaseCallLocks(callId: String) {
        synchronized(lock) {
            wakeLockRefs.remove(callId)
            if (wakeLockRefs.isEmpty()) {
                runCatching { if (callWakeLock?.isHeld == true) callWakeLock?.release() }
                runCatching { if (callWifiLock?.isHeld == true) callWifiLock?.release() }
            }
        }
    }

    private fun cleanupOrphanedMixFiles(context: Context) {
        ioWorker.execute {
            runCatching {
                val dir = File(context.filesDir, "recordings")
                dir.listFiles { f -> f.isFile && (f.name.endsWith(".mix") || f.name.endsWith(".wav.tmp")) }
                    ?.forEach { runCatching { it.delete() } }
            }
        }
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

    fun canAttachMedia(callId: String): Boolean =
        activeAgents.containsKey(callId) || aiRequested.contains(callId)

    /**
     * Attaches the app-side end of a Binder-delivered `ParcelFileDescriptor.createSocketPair()`.
     * Returns false if [callId] is no longer active (caller closes both FDs).
     */
    fun attachMediaPipe(callId: String, localPfd: android.os.ParcelFileDescriptor): Boolean {
        if (!canAttachMedia(callId)) return false
        val conn = LocalMediaChannel.fromParcelFileDescriptor(localPfd)
        localMediaConns.put(callId, conn)?.close()
        Log.i(TAG, "binder media pipe attached for $callId")
        db.addEvent(callId, "audio.pipe_attached", mapOf("transport" to "binder_fd"))
        updateLiveState(liveAgentState.copy(callId = callId, audioStatus = "live"))
        activeAgents[callId]?.markAudioLive()

        Thread({
            var rxFrames = 0L
            var rxNonZero = 0L
            var rxMaxAmp = 0
            try {
                while (true) {
                    val (type, bytes) = conn.readFrame() ?: break
                    when (type) {
                        LocalMediaChannel.TYPE_CALLER_PCM -> {
                            rxFrames++
                            var peak = 0
                            var i = 0
                            while (i + 1 < bytes.size) {
                                val sample = (bytes[i].toInt() and 0xFF) or (bytes[i + 1].toInt() shl 8)
                                val amp = kotlin.math.abs(sample.toShort().toInt())
                                if (amp > peak) peak = amp
                                i += 2
                            }
                            if (peak > 0) rxNonZero++
                            if (peak > rxMaxAmp) rxMaxAmp = peak
                            if (rxFrames == 1L || rxFrames == 50L || rxFrames == 100L || rxFrames == 250L || rxFrames % 500L == 0L) {
                                Log.i(TAG, "pipe caller PCM $callId frame=$rxFrames nonZero=$rxNonZero maxAmp=$rxMaxAmp")
                                if (rxFrames == 100L) {
                                    db.addEvent(callId, "audio.rx_stats", mapOf("frames" to "$rxFrames", "nonZero" to "$rxNonZero", "maxAmp" to "$rxMaxAmp"))
                                }
                            }
                            activeRecorders[callId]?.recordCaller(bytes)
                            activeAgents[callId]?.onCallerAudio(bytes)
                        }
                        LocalMediaChannel.TYPE_CONTROL_JSON -> {
                            handleMediaControlFrame(callId, bytes.toString(Charsets.UTF_8))
                        }
                    }
                }
            } catch (e: Exception) {
                Log.i(TAG, "binder media pipe ended for $callId: ${e.message}")
            } finally {
                Log.i(TAG, "binder media pipe closed for $callId (rxFrames=$rxFrames nonZero=$rxNonZero maxAmp=$rxMaxAmp)")
                db.addEvent(callId, "audio.pipe_closed", mapOf("frames" to "$rxFrames", "nonZero" to "$rxNonZero", "maxAmp" to "$rxMaxAmp"))
                localMediaConns.remove(callId, conn)
                conn.close()
            }
        }, "cm-pipe-${callId.takeLast(6)}").apply { isDaemon = true; start() }
        return true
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

                override fun authorizeWebSocket(req: EmbeddedHttpServer.HttpRequest): Boolean {
                    if (req.path != "/v1/device-media") return false
                    if (req.query["callId"].isNullOrBlank()) return false
                    val supplied = req.headers["x-device-token"].orEmpty().toByteArray(Charsets.UTF_8)
                    val expected = internalToken().toByteArray(Charsets.UTF_8)
                    val ok = expected.isNotEmpty() && MessageDigest.isEqual(supplied, expected)
                    if (!ok) {
                        Log.w(TAG, "rejected unauthorized loopback media ws")
                    }
                    return ok
                }

                override fun acceptWebSocket(req: EmbeddedHttpServer.HttpRequest, ws: EmbeddedWebSocket): Boolean {
                    if (!authorizeWebSocket(req)) return false
                    val callId = req.query["callId"].orEmpty()
                    if (callId.isBlank()) return false

                    mediaSockets.put(callId, ws)?.close()
                    Log.i(TAG, "shell audio socket attached for $callId")
                    updateLiveState(liveAgentState.copy(callId = callId, audioStatus = "live"))
                    activeAgents[callId]?.markAudioLive()

                    var rxFrames = 0L
                    var rxNonZero = 0L
                    var rxMaxAmp = 0
                    var loggedFirstFrame = false
                    try {
                        while (true) {
                            when (val frame = ws.readFrame() ?: break) {
                                is EmbeddedWebSocket.Frame.Binary -> {
                                    rxFrames++
                                    val bytes = frame.bytes
                                    var framePeak = 0
                                    var i = 0
                                    while (i + 1 < bytes.size) {
                                        val sample = (bytes[i].toInt() and 0xFF) or (bytes[i + 1].toInt() shl 8)
                                        val amp = kotlin.math.abs(sample.toShort().toInt())
                                        if (amp > framePeak) framePeak = amp
                                        i += 2
                                    }
                                    if (framePeak > 0) rxNonZero++
                                    if (framePeak > rxMaxAmp) rxMaxAmp = framePeak
                                    if (!loggedFirstFrame) {
                                        loggedFirstFrame = true
                                        Log.i(TAG, "first caller PCM frame for $callId (${bytes.size} bytes, peak=$framePeak)")
                                    } else if (rxFrames == 100L) {
                                        Log.i(TAG, "caller PCM stats for $callId @2s: frames=$rxFrames nonZero=$rxNonZero maxAmp=$rxMaxAmp")
                                    }
                                    activeRecorders[callId]?.recordCaller(bytes)
                                    activeAgents[callId]?.onCallerAudio(bytes)
                                }
                                is EmbeddedWebSocket.Frame.Text -> {
                                    handleMediaControlFrame(callId, frame.text)
                                }
                                EmbeddedWebSocket.Frame.Closed -> break
                            }
                        }
                    } catch (e: Exception) {
                        Log.i(TAG, "shell audio socket ended for $callId: ${e.message}")
                    } finally {
                        Log.i(TAG, "shell audio socket closed for $callId (rxFrames=$rxFrames nonZero=$rxNonZero maxAmp=$rxMaxAmp)")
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
                val msg = GeminiLiveProtocol.redactSecrets(json.optString("message").ifBlank { "audio engine error" })
                Log.e(TAG, "audio error for $callId: $msg")
                db.addEvent(callId, "audio.error", mapOf("error" to msg))
                updateLiveState(liveAgentState.copy(callId = callId, audioStatus = "error", error = msg))
            }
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

}
