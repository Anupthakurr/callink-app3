package com.callmind.ai.agent

import android.util.Log
import com.callmind.ai.audio.MediaStream
import com.callmind.ai.backend.PromptBuilder
import com.callmind.ai.backend.SavedMessage
import com.callmind.ai.backend.TranscriptLine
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
    private var lastResamplerRate = 24_000

    fun start() {
        if (closed.get()) return
        options.onStatus("connecting", null)
        val request = Request.Builder()
            .url(GeminiLiveProtocol.buildWsUrl(options.apiKey))
            .build()
        socket = client.newWebSocket(request, listener)
        maxDurationTask = scheduler.schedule({
            if (!closed.get()) {
                Log.i(TAG, "max call duration reached for ${options.callId}")
                options.onHangupRequested()
                stop()
            }
        }, options.maxDurationMinutes.toLong().coerceIn(1L, 30L), TimeUnit.MINUTES)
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
            Log.i(TAG, "Gemini Live setupComplete for ${options.callId}")
            maybeGreet()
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
            if (inText.isNotEmpty()) appendTranscript("caller", inText)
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
                val msg = SavedMessage(
                    callId = options.callId,
                    remoteNumber = options.remoteNumber,
                    direction = options.direction,
                    callerName = args.optClean("caller_name"),
                    reason = args.optClean("reason"),
                    callbackNumber = args.optClean("callback_number"),
                    urgency = args.optClean("urgency")?.takeIf { it in setOf("low", "normal", "high") } ?: "normal",
                    outcome = "message_taken",
                    takenAt = Instant.now().toString(),
                )
                options.onMessageSaved(msg)
                "Message saved for ${options.ownerName}."
            }
            "save_call_summary" -> {
                val outcome = args.optClean("outcome") ?: "completed"
                val summary = args.optClean("summary")
                val msg = SavedMessage(
                    callId = options.callId,
                    remoteNumber = options.remoteNumber,
                    direction = options.direction,
                    callerName = args.optClean("person_name"),
                    reason = summary,
                    callbackNumber = args.optClean("callback_number"),
                    urgency = args.optClean("urgency")?.takeIf { it in setOf("low", "normal", "high") } ?: "normal",
                    outcome = outcome,
                    takenAt = Instant.now().toString(),
                )
                options.onMessageSaved(msg)
                "Call summary saved."
            }
            "end_call" -> {
                if (hangupRequested.compareAndSet(false, true)) {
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
        synchronized(outBuffer) { outBuffer.reset() }
        playbackEndsAtMs = System.currentTimeMillis()
        options.sink.clearPlayback()
    }

    private fun scheduleHangupAfterSpeech() {
        val waitMs = (playbackEndsAtMs - System.currentTimeMillis()).coerceAtLeast(0L) + 850L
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
        Log.e(TAG, "agent ${options.callId} failed: $message")
        maxDurationTask?.cancel(false)
        hangupTask?.cancel(false)
        runCatching { socket?.close(1011, "error") }
        socket = null
        scheduler.shutdownNow()
        options.onStatus("error", message)
        options.onEnded(snapshotTranscript())
        client.dispatcher.executorService.shutdown()
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            Log.i(TAG, "Gemini Live socket opened for ${options.callId}")
            val setup = GeminiLiveProtocol.buildSetupMessage(
                model = options.model,
                voice = options.voice,
                systemPrompt = options.systemPrompt,
                direction = options.direction,
            )
            webSocket.send(setup)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            handleServerText(text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            handleServerText(bytes.utf8())
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val code = response?.code?.let { " (HTTP $it)" }.orEmpty()
            fail("${t.message ?: t.javaClass.simpleName}$code")
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            if (!closed.get() && code != 1000) {
                fail("Gemini closed ($code): ${reason.ifBlank { "check API key / model name" }}")
            } else {
                stop()
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (!closed.get()) stop()
        }
    }

    private fun JSONObject.optClean(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).trim().takeIf { it.isNotEmpty() }
    }

    private companion object {
        const val TAG = "GeminiLiveCallAgent"
    }
}
