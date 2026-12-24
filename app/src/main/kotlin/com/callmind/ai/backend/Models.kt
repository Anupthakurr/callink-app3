package com.callmind.ai.backend

import org.json.JSONArray
import org.json.JSONObject

data class CallRecord(
    val id: String,
    val remoteNumber: String,
    val direction: String, // "incoming" | "outgoing" | "test"
    val state: String,
    val mode: String,      // "ai" | "manual"
    val prompt: String? = null,
    val voice: String? = null,
    val summary: String? = null,
    val disconnectCause: String? = null,
    val createdAt: String,
    val updatedAt: String,
    val answeredAt: String? = null,
    val endedAt: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("remoteNumber", remoteNumber)
        .put("direction", direction)
        .put("state", state)
        .put("mode", mode)
        .put("prompt", prompt ?: JSONObject.NULL)
        .put("voice", voice ?: JSONObject.NULL)
        .put("summary", summary ?: JSONObject.NULL)
        .put("disconnectCause", disconnectCause ?: JSONObject.NULL)
        .put("createdAt", createdAt)
        .put("updatedAt", updatedAt)
        .put("answeredAt", answeredAt ?: JSONObject.NULL)
        .put("endedAt", endedAt ?: JSONObject.NULL)
}

data class TranscriptLine(
    val role: String, // "caller" | "agent"
    val text: String,
    val at: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("role", role)
        .put("text", text)
        .put("at", at)

    companion object {
        fun listToJson(lines: List<TranscriptLine>): JSONArray =
            JSONArray().apply { lines.forEach { put(it.toJson()) } }

        fun listFromJson(raw: String?): List<TranscriptLine> {
            if (raw.isNullOrBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(raw)
                buildList(arr.length()) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        add(
                            TranscriptLine(
                                role = obj.optString("role", "caller"),
                                text = obj.optString("text", ""),
                                at = obj.optString("at", ""),
                            ),
                        )
                    }
                }
            }.getOrDefault(emptyList())
        }
    }
}

data class SavedMessage(
    val callId: String,
    val remoteNumber: String,
    val direction: String,
    val callerName: String? = null,
    val reason: String? = null,
    val callbackNumber: String? = null,
    val urgency: String = "normal", // "low" | "normal" | "high"
    val outcome: String? = null,
    val takenAt: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("callId", callId)
        .put("remoteNumber", remoteNumber)
        .put("direction", direction)
        .put("callerName", callerName ?: JSONObject.NULL)
        .put("reason", reason ?: JSONObject.NULL)
        .put("callbackNumber", callbackNumber ?: JSONObject.NULL)
        .put("urgency", urgency)
        .put("outcome", outcome ?: JSONObject.NULL)
        .put("takenAt", takenAt)
}

data class CallEventRecord(
    val id: Long,
    val callId: String,
    val event: String,
    val payload: String,
    val at: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("callId", callId)
        .put("event", event)
        .put("payload", runCatching { JSONObject(payload) }.getOrElse { JSONObject() })
        .put("at", at)
}

data class AppSettings(
    val geminiApiKey: String = "",
    val geminiModel: String = DEFAULT_MODEL,
    val voice: String = DEFAULT_VOICE,
    val ownerName: String = "Me",
    val ownerAbout: String = "",
    val autoAnswer: Boolean = false,
    val autoAnswerDelaySec: Int = 1,
    val outboundIntro: String = "",
    val maxCallMinutes: Int = 5,
    val restApiEnabled: Boolean = true,
    val restAllowLan: Boolean = false,
    val restPort: Int = DEFAULT_REST_PORT,
    val preferredPhoneAccountId: String = "",
    val restApiKey: String = "",
    val internalToken: String = "",
) {
    val geminiConfigured: Boolean get() = geminiApiKey.isNotBlank()

    fun toPublicJson(): JSONObject = JSONObject()
        .put("geminiConfigured", geminiConfigured)
        .put("geminiApiKeyHint", if (geminiApiKey.length >= 4) "...${geminiApiKey.takeLast(4)}" else JSONObject.NULL)
        .put("geminiModel", geminiModel)
        .put("voice", voice)
        .put("ownerName", ownerName)
        .put("ownerAbout", ownerAbout)
        .put("autoAnswer", autoAnswer)
        .put("autoAnswerDelaySec", autoAnswerDelaySec)
        .put("outboundIntro", outboundIntro)
        .put("maxCallMinutes", maxCallMinutes)
        .put("restApiEnabled", restApiEnabled)
        .put("restAllowLan", restAllowLan)
        .put("restPort", restPort)
        .put("preferredPhoneAccountId", preferredPhoneAccountId.ifBlank { JSONObject.NULL })

    companion object {
        const val DEFAULT_MODEL = "gemini-3.8-live"
        const val DEFAULT_VOICE = "Kore"
        const val DEFAULT_REST_PORT = 8787
        val PRESET_VOICES = listOf("Kore", "Puck", "Charon", "Fenrir", "Aoede")
        val PRESET_MODELS = listOf("gemini-3.8-live", "gemini-live-1", "gemini-2.5-flash-native-audio-preview-09-2025")
    }
}

data class AgentLiveState(
    val callId: String? = null,
    val status: String = "off", // off | waiting | connecting | live | ended | error
    val audioStatus: String = "idle", // idle | starting | live | error
    val error: String? = null,
    val transcript: List<TranscriptLine> = emptyList(),
    val isTestCall: Boolean = false,
)
