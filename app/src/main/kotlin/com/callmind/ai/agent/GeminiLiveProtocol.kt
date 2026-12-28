package com.callmind.ai.agent

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/** Pure JSON frame builders and parsers for Gemini Live `BidiGenerateContent` WebSocket API. */
object GeminiLiveProtocol {
    const val WS_BASE =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    fun buildWsUrl(apiKey: String): String =
        "$WS_BASE?key=${URLEncoder.encode(apiKey.trim(), Charsets.UTF_8.name())}"

    /** Masks query-string API keys and bearer tokens before logging or persisting error strings. */
    fun redactSecrets(text: String): String = text
        .replace(KEY_QUERY_REGEX, "$1[REDACTED]")
        .replace(BEARER_REGEX, "$1 [REDACTED]")

    private val KEY_QUERY_REGEX = Regex("""([?&](?:key|token|api_key)=)[^&\s"'<>]+""", RegexOption.IGNORE_CASE)
    private val BEARER_REGEX = Regex("""(Bearer)\s+[A-Za-z0-9._\-+/=]+""", RegexOption.IGNORE_CASE)

    fun normalizeModel(model: String): String {
        val trimmed = model.trim()
        return if (trimmed.startsWith("models/")) trimmed else "models/$trimmed"
    }

    fun buildSetupMessage(
        model: String,
        voice: String,
        systemPrompt: String,
        direction: String,
    ): String {
        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put(
                "speechConfig",
                JSONObject().put(
                    "voiceConfig",
                    JSONObject().put(
                        "prebuiltVoiceConfig",
                        JSONObject().put("voiceName", voice.trim().ifBlank { "Kore" }),
                    ),
                ),
            )
        val systemInstruction = JSONObject().put(
            "parts",
            JSONArray().put(JSONObject().put("text", systemPrompt)),
        )
        val tools = JSONArray().put(
            JSONObject().put("functionDeclarations", buildToolDeclarations(direction)),
        )
        val setup = JSONObject()
            .put("model", normalizeModel(model))
            .put("generationConfig", generationConfig)
            .put("systemInstruction", systemInstruction)
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
            .put("tools", tools)
        return JSONObject().put("setup", setup).toString()
    }

    fun buildAudioMessage(base64Pcm: String, sampleRate: Int = 16_000): String =
        JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject()
                    .put("data", base64Pcm)
                    .put("mimeType", "audio/pcm;rate=$sampleRate"),
            ),
        ).toString()

    fun buildClientTextTurn(text: String): String =
        JSONObject().put(
            "clientContent",
            JSONObject()
                .put(
                    "turns",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", text))),
                    ),
                )
                .put("turnComplete", true),
        ).toString()

    fun buildToolResponse(id: String, name: String, result: String): String =
        JSONObject().put(
            "toolResponse",
            JSONObject().put(
                "functionResponses",
                JSONArray().put(
                    JSONObject()
                        .put("id", id)
                        .put("name", name)
                        .put("response", JSONObject().put("result", result)),
                ),
            ),
        ).toString()

    private fun buildToolDeclarations(direction: String): JSONArray {
        val list = JSONArray()
        if (direction == "outgoing") {
            list.put(
                JSONObject()
                    .put("name", "save_call_summary")
                    .put("description", "Save the outcome and summary of this outgoing call before saying goodbye.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject()
                                    .put(
                                        "outcome",
                                        JSONObject()
                                            .put("type", "STRING")
                                            .put("description", "Short status such as completed, confirmed, voicemail, callback_requested, declined"),
                                    )
                                    .put(
                                        "summary",
                                        JSONObject()
                                            .put("type", "STRING")
                                            .put("description", "Concise summary of what was discussed and agreed"),
                                    )
                                    .put(
                                        "person_name",
                                        JSONObject()
                                            .put("type", "STRING")
                                            .put("description", "Name of the person spoken to, if given"),
                                    )
                                    .put(
                                        "callback_number",
                                        JSONObject()
                                            .put("type", "STRING")
                                            .put("description", "Callback number if mentioned"),
                                    )
                                    .put(
                                        "urgency",
                                        JSONObject()
                                            .put("type", "STRING")
                                            .put("enum", JSONArray().put("low").put("normal").put("high")),
                                    ),
                            )
                            .put("required", JSONArray().put("outcome").put("summary")),
                    ),
            )
        } else {
            list.put(
                JSONObject()
                    .put("name", "take_message")
                    .put("description", "Save the caller's message for the phone owner once you know who is calling and why.")
                    .put(
                        "parameters",
                        JSONObject()
                            .put("type", "OBJECT")
                            .put(
                                "properties",
                                JSONObject()
                                    .put(
                                        "caller_name",
                                        JSONObject().put("type", "STRING").put("description", "Caller's name as they said it"),
                                    )
                                    .put(
                                        "reason",
                                        JSONObject().put("type", "STRING").put("description", "Why they are calling, one or two sentences"),
                                    )
                                    .put(
                                        "callback_number",
                                        JSONObject().put("type", "STRING").put("description", "Number to call back, if different"),
                                    )
                                    .put(
                                        "urgency",
                                        JSONObject()
                                            .put("type", "STRING")
                                            .put("enum", JSONArray().put("low").put("normal").put("high")),
                                    ),
                            )
                            .put("required", JSONArray().put("reason")),
                    ),
            )
        }
        list.put(
            JSONObject()
                .put("name", "end_call")
                .put(
                    "description",
                    "Hang up ONLY after the other person explicitly says goodbye, says nothing else, asks to hang up, declines/opts out, or it is voicemail/carrier recording. Never treat 'yes', 'yeah', 'ja', 'haan', 'okay', or wanting to keep chatting as permission to hang up.",
                )
                .put("parameters", JSONObject().put("type", "OBJECT").put("properties", JSONObject())),
        )
        return list
    }
}
