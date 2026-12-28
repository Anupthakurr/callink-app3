package com.callmind.ai.agent

import android.util.Log
import com.callmind.ai.BuildConfig
import com.callmind.ai.audio.MediaStream
import com.callmind.ai.backend.PromptBuilder
import com.callmind.ai.backend.SavedMessage
import com.callmind.ai.backend.TranscriptLine
import com.callmind.ai.security.NativeVault
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Embedded Gemini Live voice agent running directly inside the Android app.
 * Connects straight to Gemini's `BidiGenerateContent` WebSocket with zero external server.
 */
class GeminiLiveCallAgent(private val options: Options) {
    interface AudioSink {
        fun sendAudio(pcm16kFrame: ByteArray)
        fun clearPlayback()
    }

    data class Options(
        val callId: String,
        val remoteNumber: String,
        val direction: String, // "incoming" | "outgoing" | "test"
        val apiKey: String,
        val model: String,
        val voice: String,
        val systemPrompt: String,
        val ownerName: String,
        val defaultLanguage: String = "auto",
        val maxDurationMinutes: Int = 5,
        val sink: AudioSink,
        val onStatus: (status: String, error: String?) -> Unit,
        val onTranscript: (lines: List<TranscriptLine>) -> Unit,
        val onMessageSaved: (SavedMessage) -> Unit,
        val onHangupRequested: () -> Unit,
        val onEnded: (lines: List<TranscriptLine>) -> Unit,
        val onDebugEvent: ((event: String, payload: Map<String, String>) -> Unit)? = null,
    )

    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val scheduler = Executors.newSingleThreadScheduledExecutor { Thread(it, "gemini-agent-${options.callId.takeLast(6)}") }
    private val resampler = PcmResampler(24_000, MediaStream.SAMPLE_RATE)
    private val outBuffer = ByteArrayOutputStream()
    private val transcriptLines = mutableListOf<TranscriptLine>()

    private val closed = AtomicBoolean(false)
    private val setupReady = AtomicBoolean(false)
    private val phoneAudioLive = AtomicBoolean(false)
    private val greeted = AtomicBoolean(false)
    private val hangupRequested = AtomicBoolean(false)

    @Volatile
    private var socket: WebSocket? = null

    @Volatile
    private var playbackEndsAtMs = 0L

    private var maxDurationTask: ScheduledFuture<*>? = null
    private var hangupTask: ScheduledFuture<*>? = null
    private var reconnectTask: ScheduledFuture<*>? = null
    private var setupTimeoutTask: ScheduledFuture<*>? = null
    private var lastResamplerRate = 24_000

    @Volatile
    private var socketStartedAtMs = 0L

    @Volatile
    private var reconnectAttempts = 0

    @Volatile
    private var lastSavedOutcome: String? = null

    @Volatile
    private var lastSavedUrgency: String? = null

    fun start() {
        if (closed.get()) return
        options.onStatus("connecting", null)
        openSocket()
        maxDurationTask = scheduler.schedule({
            if (!closed.get()) {
                Log.i(TAG, "max call duration reached for ${options.callId}")
                options.onDebugEvent?.invoke(
                    "ai.max_duration",
                    mapOf("minutes" to options.maxDurationMinutes.toString()),
                )
                options.onHangupRequested()
                stop()
            }
        }, options.maxDurationMinutes.toLong().coerceIn(1L, 30L), TimeUnit.MINUTES)
    }

    private fun openSocket() {
        if (closed.get()) return
        if (!BuildConfig.DEBUG && !NativeVault.isVerifiedOk()) {
            fail("Integrity check failed")
            return
        }
        socketStartedAtMs = System.currentTimeMillis()
        setupTimeoutTask?.cancel(false)
        setupTimeoutTask = scheduler.schedule({
            if (!closed.get() && !setupReady.get() && !hangupRequested.get()) {
                val elapsed = System.currentTimeMillis() - socketStartedAtMs
                options.onDebugEvent?.invoke("ai.setup_timeout", mapOf("ms" to elapsed.toString()))
                if (!tryReconnect(null, "setup_timeout")) {
                    fail("Gemini setup timed out after ${elapsed}ms")
                }
            }
        }, SETUP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        val request = Request.Builder()
            .url(GeminiLiveProtocol.buildWsUrl(options.apiKey))
            .build()
        socket = client.newWebSocket(request, listener)
    }

    /** Marks the phone/mic audio path as active; triggers initial AI greeting once Gemini setup is complete. */
    fun markAudioLive() {
        phoneAudioLive.set(true)
        maybeGreet()
    }

    /** Sends raw 16 kHz mono s16le PCM from caller (or mic) directly to Gemini Live. */
    fun onCallerAudio(pcm16k: ByteArray) {
        if (closed.get() || !setupReady.get() || !phoneAudioLive.get() || pcm16k.isEmpty()) return
        val ws = socket ?: return
        val b64 = Base64.getEncoder().encodeToString(pcm16k)
        ws.send(GeminiLiveProtocol.buildAudioMessage(b64, MediaStream.SAMPLE_RATE))
    }

    /** Sends a typed test message into an active live session (used by the in-app Voice Studio). */
    fun sendUserText(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty() || closed.get() || !setupReady.get()) return false
        val ws = socket ?: return false
        appendTranscript("caller", clean)
        return ws.send(GeminiLiveProtocol.buildClientTextTurn(clean))
    }

    fun snapshotTranscript(): List<TranscriptLine> = synchronized(transcriptLines) {
        transcriptLines.toList()
    }

    fun stop() {
        if (!closed.compareAndSet(false, true)) return
        maxDurationTask?.cancel(false)
        hangupTask?.cancel(false)
        reconnectTask?.cancel(false)
        setupTimeoutTask?.cancel(false)
        runCatching { socket?.close(1000, "call_ended") }
        socket = null
        scheduler.shutdownNow()
        val finalLines = snapshotTranscript()
        options.onStatus("ended", null)
        options.onEnded(finalLines)
        client.dispatcher.executorService.shutdown()
    }

    private fun maybeGreet() {
        if (closed.get() || !setupReady.get() || !phoneAudioLive.get()) return
        if (!greeted.compareAndSet(false, true)) return
        options.onStatus("live", null)
        val delayMs = if (options.direction == "outgoing") 300L else 50L
        scheduler.schedule({
            if (closed.get()) return@schedule
            val trigger = PromptBuilder.greetingTrigger(options.direction, options.defaultLanguage)
            socket?.send(GeminiLiveProtocol.buildClientTextTurn(trigger))
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun handleServerText(text: String) {
        if (closed.get()) return
        val root = runCatching { JSONObject(text) }.getOrElse { return }

        if (root.has("setupComplete")) {
            setupReady.set(true)
            setupTimeoutTask?.cancel(false)
            val recovered = reconnectAttempts > 0
            reconnectAttempts = 0
            val elapsed = System.currentTimeMillis() - socketStartedAtMs
            options.onDebugEvent?.invoke("ai.setup_complete", mapOf("ms" to elapsed.toString(), "recovered" to recovered.toString()))
            Log.i(TAG, "Gemini Live setupComplete for ${options.callId} in ${elapsed}ms (recovered=$recovered)")
            if (recovered) {
                options.onStatus("live", null)
                resumeAfterReconnect()
            } else {
                maybeGreet()
            }
            return
        }

        root.optJSONObject("serverContent")?.let { content ->
            if (!hangupRequested.get()) {
                val parts = content.optJSONObject("modelTurn")?.optJSONArray("parts")
                if (parts != null) {
                    for (i in 0 until parts.length()) {
                        val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                        val data = inline.optString("data")
                        if (data.isNotEmpty()) {
                            handleAgentAudio(data, inline.optString("mimeType", "audio/pcm;rate=24000"))
                        }
                    }
                }
                val outText = content.optJSONObject("outputTranscription")?.optString("text").orEmpty()
                if (outText.isNotEmpty()) appendTranscript("agent", outText)
            }
            if (content.optBoolean("interrupted", false)) {
                handleInterruption()
            }
            val inText = content.optJSONObject("inputTranscription")?.optString("text").orEmpty()
            if (inText.isNotEmpty()) {
                if (inText.any { it.isLetterOrDigit() }) {
                    cancelPendingHangup("caller_spoke")
                }
                appendTranscript("caller", inText)
            }
        }

        root.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            for (i in 0 until calls.length()) {
                val call = calls.optJSONObject(i) ?: continue
                val id = call.optString("id")
                val name = call.optString("name")
                val args = call.optJSONObject("args") ?: JSONObject()
                val result = runTool(name, args)
                socket?.send(GeminiLiveProtocol.buildToolResponse(id, name, result))
            }
        }

        root.optJSONObject("error")?.let { err ->
            fail(err.optString("message").ifBlank { err.toString() })
        }
    }

    private fun runTool(name: String, args: JSONObject): String {
        return when (name) {
            "take_message" -> {
                val urgency = args.optClean("urgency")?.takeIf { it in setOf("low", "normal", "high") } ?: "normal"
                lastSavedOutcome = "message_taken"
                lastSavedUrgency = urgency
                val msg = SavedMessage(
                    callId = options.callId,
                    remoteNumber = options.remoteNumber,
                    direction = options.direction,
                    callerName = args.optClean("caller_name"),
                    reason = args.optClean("reason"),
                    callbackNumber = args.optClean("callback_number"),
                    urgency = urgency,
                    outcome = "message_taken",
                    takenAt = Instant.now().toString(),
                )
                options.onMessageSaved(msg)
                "Message saved for ${options.ownerName}. Keep the call open and ask if there is anything else before saying goodbye."
            }
            "save_call_summary" -> {
                val outcome = args.optClean("outcome") ?: "completed"
                val summary = args.optClean("summary")
                val urgency = args.optClean("urgency")?.takeIf { it in setOf("low", "normal", "high") } ?: "normal"
                lastSavedOutcome = outcome.lowercase()
                lastSavedUrgency = urgency
                val msg = SavedMessage(
                    callId = options.callId,
                    remoteNumber = options.remoteNumber,
                    direction = options.direction,
                    callerName = args.optClean("person_name"),
                    reason = summary,
                    callbackNumber = args.optClean("callback_number"),
                    urgency = urgency,
                    outcome = outcome,
                    takenAt = Instant.now().toString(),
                )
                options.onMessageSaved(msg)
                "Call summary saved. Do not hang up yet unless the other person has confirmed they are finished or asked to end the call."
            }
            "end_call" -> {
                val lastCallerText = synchronized(transcriptLines) {
                    transcriptLines.lastOrNull { it.role == "caller" }?.text.orEmpty()
                }
                if (!shouldAllowAiHangup(lastCallerText, lastSavedOutcome)) {
                    Log.i(
                        TAG,
                        "blocked AI end_call for ${options.callId} (outcome=$lastSavedOutcome, lastCaller='${lastCallerText.take(60)}')",
                    )
                    options.onDebugEvent?.invoke(
                        "ai.hangup_blocked",
                        mapOf("outcome" to lastSavedOutcome.orEmpty()),
                    )
                    return "Call NOT ended: the other person has NOT said goodbye, declined, or asked to hang up. " +
                        "Do NOT say goodbye or disconnect. Remember that a short 'yes', 'yeah', 'ja', 'haan', or 'okay' " +
                        "after 'is there anything else?' means they DO want to keep talking. Respond warmly and continue listening."
                }
                if (hangupRequested.compareAndSet(false, true)) {
                    options.onDebugEvent?.invoke("ai.hangup_scheduled", mapOf("outcome" to lastSavedOutcome.orEmpty()))
                    scheduleHangupAfterSpeech()
                }
                "Ending the call now. Do not speak further."
            }
            else -> "Unknown tool."
        }
    }

    private fun handleAgentAudio(base64: String, mimeType: String) {
        val raw = runCatching { Base64.getDecoder().decode(base64) }.getOrNull() ?: return
        val rate = PcmResampler.parseSampleRate(mimeType, 24_000)
        val pcm16k = if (rate == MediaStream.SAMPLE_RATE) {
            raw
        } else {
            synchronized(outBuffer) {
                if (rate != lastResamplerRate) {
                    lastResamplerRate = rate
                    return@synchronized PcmResampler(rate, MediaStream.SAMPLE_RATE).process(raw)
                }
                resampler.process(raw)
            }
        }
        synchronized(outBuffer) {
            outBuffer.write(pcm16k)
            val all = outBuffer.toByteArray()
            var offset = 0
            while (offset + MediaStream.FRAME_BYTES <= all.size) {
                val frame = all.copyOfRange(offset, offset + MediaStream.FRAME_BYTES)
                sendFrame(frame)
                offset += MediaStream.FRAME_BYTES
            }
            outBuffer.reset()
            if (offset < all.size) {
                outBuffer.write(all, offset, all.size - offset)
            }
        }
    }

    private fun sendFrame(frame: ByteArray) {
        options.sink.sendAudio(frame)
        val now = System.currentTimeMillis()
        val frameMs = (frame.size / 2L * 1000L) / MediaStream.SAMPLE_RATE
        playbackEndsAtMs = maxOf(playbackEndsAtMs, now) + frameMs
    }

    private fun handleInterruption() {
        cancelPendingHangup("caller_interrupted")
        synchronized(outBuffer) { outBuffer.reset() }
        playbackEndsAtMs = System.currentTimeMillis()
        options.sink.clearPlayback()
    }

    private fun cancelPendingHangup(reason: String) {
        if (isTerminalOutcome(lastSavedOutcome)) return
        if (!hangupRequested.compareAndSet(true, false)) return
        hangupTask?.cancel(false)
        hangupTask = null
        Log.i(TAG, "canceled pending hangup for ${options.callId} ($reason)")
        options.onDebugEvent?.invoke("ai.hangup_canceled", mapOf("reason" to reason))
    }

    private fun scheduleHangupAfterSpeech() {
        val waitMs = (playbackEndsAtMs - System.currentTimeMillis()).coerceAtLeast(0L) + HANGUP_TAIL_MS
        hangupTask = scheduler.schedule({
            if (!closed.get()) options.onHangupRequested()
        }, waitMs, TimeUnit.MILLISECONDS)
    }

    private fun appendTranscript(role: String, chunk: String) {
        val snapshot = synchronized(transcriptLines) {
            val last = transcriptLines.lastOrNull()
            if (last != null && last.role == role) {
                transcriptLines[transcriptLines.lastIndex] = last.copy(text = last.text + chunk)
            } else {
                transcriptLines.add(TranscriptLine(role = role, text = chunk.trimStart(), at = Instant.now().toString()))
            }
            transcriptLines.toList()
        }
        options.onTranscript(snapshot)
    }

    private fun fail(message: String) {
        if (!closed.compareAndSet(false, true)) return
        val safeMessage = GeminiLiveProtocol.redactSecrets(message)
        Log.e(TAG, "agent ${options.callId} failed: $safeMessage")
        maxDurationTask?.cancel(false)
        hangupTask?.cancel(false)
        reconnectTask?.cancel(false)
        setupTimeoutTask?.cancel(false)
        runCatching { socket?.close(1011, "error") }
        socket = null
        scheduler.shutdownNow()
        options.onStatus("error", safeMessage)
        options.onEnded(snapshotTranscript())
        client.dispatcher.executorService.shutdown()
    }

    private fun tryReconnect(wsCode: Int?, reason: String): Boolean {
        if (closed.get() || hangupRequested.get()) return false
        if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) return false
        val safeReason = GeminiLiveProtocol.redactSecrets(reason)
        if (!shouldRetryDisconnect(wsCode, safeReason)) return false

        val attempt = ++reconnectAttempts
        val delayMs = RECONNECT_DELAYS_MS[(attempt - 1).coerceAtMost(RECONNECT_DELAYS_MS.lastIndex)]
        setupReady.set(false)
        setupTimeoutTask?.cancel(false)
        synchronized(outBuffer) { outBuffer.reset() }
        runCatching { socket?.cancel() }
        socket = null
        options.onDebugEvent?.invoke("ai.reconnecting", mapOf("attempt" to attempt.toString(), "reason" to safeReason.take(80)))
        Log.w(TAG, "transient Gemini drop for ${options.callId} ($safeReason); retry $attempt/$MAX_RECONNECT_ATTEMPTS in ${delayMs}ms")
        options.onStatus("reconnecting", "Network changed — reconnecting AI ($attempt/$MAX_RECONNECT_ATTEMPTS)...")
        reconnectTask = scheduler.schedule({
            if (!closed.get() && !hangupRequested.get()) openSocket()
        }, delayMs, TimeUnit.MILLISECONDS)
        return true
    }

    private fun resumeAfterReconnect() {
        val recent = snapshotTranscript().takeLast(6)
        if (recent.isEmpty()) {
            maybeGreet()
            return
        }
        val summary = recent.joinToString(" | ") { "${it.role}: ${it.text}" }
        val resumePrompt = "[Connection briefly switched networks and is restored. Continue the call naturally without repeating your greeting. Recent lines: $summary]"
        scheduler.schedule({
            if (!closed.get() && setupReady.get()) {
                socket?.send(GeminiLiveProtocol.buildClientTextTurn(resumePrompt))
            }
        }, 120L, TimeUnit.MILLISECONDS)
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (webSocket !== socket || closed.get()) return
            val elapsed = System.currentTimeMillis() - socketStartedAtMs
            options.onDebugEvent?.invoke("ai.ws_open", mapOf("ms" to elapsed.toString()))
            Log.i(TAG, "Gemini Live socket opened for ${options.callId} in ${elapsed}ms")
            val setup = GeminiLiveProtocol.buildSetupMessage(
                model = options.model,
                voice = options.voice,
                systemPrompt = options.systemPrompt,
                direction = options.direction,
            )
            webSocket.send(setup)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== socket) return
            handleServerText(text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (webSocket !== socket) return
            handleServerText(bytes.utf8())
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (webSocket !== socket || closed.get()) return
            val httpCode = response?.code
            val suffix = httpCode?.let { " (HTTP $it)" }.orEmpty()
            val message = "${t.message ?: t.javaClass.simpleName}$suffix"
            if (!tryReconnect(httpCode, message)) {
                fail(message)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            if (webSocket !== socket || closed.get()) return
            if (code != 1000) {
                val msg = "Gemini closed ($code): ${reason.ifBlank { "check API key / model name" }}"
                if (!tryReconnect(code, msg)) fail(msg)
            } else {
                stop()
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (webSocket !== socket || closed.get()) return
            if (code != 1000 && tryReconnect(code, "closed ($code)")) return
            stop()
        }
    }

    private fun JSONObject.optClean(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).trim().takeIf { it.isNotEmpty() }
    }

    companion object {
        private const val TAG = "GeminiLiveCallAgent"
        private const val MAX_RECONNECT_ATTEMPTS = 3
        private const val SETUP_TIMEOUT_MS = 10_000L
        private const val HANGUP_TAIL_MS = 2_200L
        private val RECONNECT_DELAYS_MS = longArrayOf(800L, 1_600L, 2_800L)

        private val ASCII_END_PATTERNS = listOf(
            Regex("""\b(good\s?bye|bye|tata|ta\s+ta|alvida|good\s+night|see\s+you|talk\s+(to\s+you\s+)?later|call\s+(me\s+)?later)\b"""),
            Regex("""\b(hang\s?up|end\s+(the\s+)?call|cut\s+(the\s+)?call|disconnect(\s+(the\s+)?call|\s+kar(\s?(do|de|dijiye|dijie))?)?)\b"""),
            Regex("""\b(nothing\s+else|that'?s\s+all|that\s+is\s+all|no\s+thanks?|no\s+thank\s+you|no\s+more)\b"""),
            Regex("""\b(not\s+interested|don'?t\s+call|do\s+not\s+call|stop\s+calling|wrong\s+number)\b"""),
            Regex("""\b(rakh\s?(do|de|dijiye|dijie|ta|ti|raha|rahi|iye|ie)|rakho|kaat\s?(do|de|dijiye|dijie|kar|karo|raha|rahi|iye|ie)|cut\s+kar(\s?(do|de|dijiye|dijie|o))?)\b"""),
            Regex("""\b(band\s?kar(\s?(do|de|dijiye|dijie|o))?|call\s?(end|cut|band|khatam|samapt)|phone\s?(rakh|kaat|cut|band))\b"""),
            Regex("""\b(kuch\s+(aur\s+)?nahi|bas\s+(itna|ab|ho\s+gaya)|nahi\s+chahiye|baad\s+mein)\b"""),
        )

        private val INDIC_END_PHRASES = listOf(
            "बाय", "टाटा", "अलविदा", "शुभ रात्रि",
            "रख दो", "रख दे", "रख दीजिए", "रख दीजिये", "रखिये", "रखिए", "रखो", "रखता", "रखती", "रख रहा", "रख रही",
            "फ़ोन रख", "फोन रख", "कॉल रख",
            "काट दो", "काट दे", "काट दीजिए", "काट दीजिये", "काटिये", "काटिए", "काटो", "कट कर",
            "फ़ोन काट", "फोन काट", "कॉल काट", "कॉल बंद", "कॉल खत्म", "कॉल समाप्त", "समाप्त कर",
            "बंद करो", "बंद कर दो", "बंद कर दे", "बंद कर दीजिए", "बंद कर दीजिये", "बंद कीजिए",
            "कुछ नहीं", "कुछ और नहीं", "और कुछ नहीं", "बस इतना", "बस हो गया", "नहीं चाहिए",
            "गलत नंबर", "बाद में बात", "बाद में कॉल",
        )

        private fun isTerminalOutcome(lastOutcome: String?): Boolean {
            val outcome = lastOutcome.orEmpty().lowercase()
            return outcome.contains("do_not_call") ||
                outcome.contains("dnc") ||
                outcome.contains("opt_out") ||
                outcome.contains("not_interested") ||
                outcome.contains("declined") ||
                outcome.contains("voicemail") ||
                outcome.contains("wrong_number")
        }

        /**
         * Allows AI-initiated `end_call` ONLY when the call hit a terminal outcome
         * (voicemail, opt-out, declined, wrong number) OR the caller's latest utterance
         * contains an explicit goodbye / nothing-else / hang-up / decline phrase.
         * Ambiguous replies like "yes", "ja", "haan", "okay", or "theek hai" never hang up.
         */
        internal fun shouldAllowAiHangup(
            lastCallerText: String,
            lastOutcome: String?,
        ): Boolean {
            if (isTerminalOutcome(lastOutcome)) return true
            val normalized = lastCallerText.trim().lowercase().replace(Regex("\\s+"), " ")
            if (normalized.isEmpty()) return false
            if (ASCII_END_PATTERNS.any { it.containsMatchIn(normalized) }) return true
            return INDIC_END_PHRASES.any { normalized.contains(it) }
        }

        internal fun shouldRetryDisconnect(code: Int?, errorMessage: String?): Boolean {
            if (code == 1000 || code == 1007 || code == 1008 || code == 400 || code == 401 || code == 403 || code == 404) {
                return false
            }
            val msg = errorMessage.orEmpty().lowercase()
            if (
                msg.contains("api key") ||
                msg.contains("unauthorized") ||
                msg.contains("permission") ||
                msg.contains("not found") ||
                msg.contains("invalid argument")
            ) {
                return false
            }
            return true
        }
    }
}
