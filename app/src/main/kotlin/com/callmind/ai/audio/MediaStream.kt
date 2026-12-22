package com.callmind.ai.audio

import org.json.JSONObject

/** Shared PCM stream constants and lightweight JSON control helpers for loopback call audio. */
object MediaStream {
    const val SAMPLE_RATE = 16_000
    const val FRAME_MS = 20
    /** 16-bit mono signed little-endian PCM: 320 samples = 640 bytes per 20 ms frame. */
    const val FRAME_BYTES = SAMPLE_RATE / 1000 * FRAME_MS * 2

    fun clearMessage(): String = """{"type":"clear"}"""

    fun statusMessage(status: String, detail: String? = null): String {
        val json = JSONObject().put("type", "status").put("status", status)
        if (!detail.isNullOrBlank()) json.put("detail", detail)
        return json.toString()
    }

    fun errorMessage(message: String): String =
        JSONObject().put("type", "error").put("message", message).toString()

    fun isClearMessage(text: String): Boolean = runCatching {
        JSONObject(text).optString("type") == "clear"
    }.getOrDefault(false)
}
