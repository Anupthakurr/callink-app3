package com.callmind.ai

import com.callmind.ai.agent.GeminiLiveProtocol
import com.callmind.ai.agent.PcmResampler
import com.callmind.ai.backend.EmbeddedWebSocket
import com.callmind.ai.backend.PromptBuilder
import com.callmind.ai.telecom.CallState
import com.callmind.ai.telecom.CallStateMapper
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CallMindCoreTest {
    @Test
    fun resamplerDownsamples24kTo16kProportionally() {
        val resampler = PcmResampler(24_000, 16_000)
        val inputSamples = 480 // 20 ms at 24 kHz
        val buf = ByteBuffer.allocate(inputSamples * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until inputSamples) buf.putShort((i * 10).toShort())
        val out = resampler.process(buf.array())
        val outSamples = out.size / 2
        assertEquals(320, outSamples)
    }

    @Test
    fun resamplerParsesMimeRate() {
        assertEquals(24_000, PcmResampler.parseSampleRate("audio/pcm;rate=24000"))
        assertEquals(16_000, PcmResampler.parseSampleRate("audio/pcm;rate=16000"))
        assertEquals(24_000, PcmResampler.parseSampleRate(null))
    }

    @Test
    fun geminiSetupMessageContainsExpectedFields() {
        val incoming = JSONObject(
            GeminiLiveProtocol.buildSetupMessage(
                model = "gemini-3.8-live",
                voice = "Kore",
                systemPrompt = "Test prompt",
                direction = "incoming",
            ),
        )
        val setup = incoming.getJSONObject("setup")
        assertEquals("models/gemini-3.8-live", setup.getString("model"))
        assertEquals(
            "Kore",
            setup.getJSONObject("generationConfig")
                .getJSONObject("speechConfig")
                .getJSONObject("voiceConfig")
                .getJSONObject("prebuiltVoiceConfig")
                .getString("voiceName"),
        )
        val fnNames = setup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        assertEquals("take_message", fnNames.getJSONObject(0).getString("name"))
        assertEquals("end_call", fnNames.getJSONObject(1).getString("name"))

        val outgoing = JSONObject(
            GeminiLiveProtocol.buildSetupMessage(
                model = "models/gemini-live-1",
                voice = "Puck",
                systemPrompt = "Book dinner",
                direction = "outgoing",
            ),
        )
        val outSetup = outgoing.getJSONObject("setup")
        assertEquals("models/gemini-live-1", outSetup.getString("model"))
        val outFns = outSetup.getJSONArray("tools").getJSONObject(0).getJSONArray("functionDeclarations")
        assertEquals("save_call_summary", outFns.getJSONObject(0).getString("name"))
    }

    @Test
    fun promptBuilderIncludesGoalAndOwnerInfo() {
        val outPrompt = PromptBuilder.outgoingPrompt("Alex", "Confirm dinner at 8 PM")
        assertTrue(outPrompt.contains("Alex"))
        assertTrue(outPrompt.contains("Confirm dinner at 8 PM"))
        assertTrue(outPrompt.contains("save_call_summary"))

        val inPrompt = PromptBuilder.incomingPrompt("Alex", "Traveling until Monday")
        assertTrue(inPrompt.contains("Alex"))
        assertTrue(inPrompt.contains("Traveling until Monday"))
        assertTrue(inPrompt.contains("take_message"))
    }

    @Test
    fun webSocketAcceptKeyMatchesRfc6455Vector() {
        // RFC 6455 Section 1.3 test vector
        assertEquals(
            "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=",
            EmbeddedWebSocket.computeAcceptKey("dGhlIHNhbXBsZSBub25jZQ=="),
        )
    }

    @Test
    fun webSocketReadsMaskedBinaryFrame() {
        val payload = byteArrayOf(1, 2, 3, 4, 5, 6)
        val mask = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val raw = ByteArrayOutputStream().apply {
            write(0x82) // FIN + binary
            write(0x80 or payload.size) // MASK + len
            write(mask)
            for (i in payload.indices) write(payload[i].toInt() xor mask[i and 3].toInt())
        }.toByteArray()

        val ws = EmbeddedWebSocket(ByteArrayInputStream(raw), ByteArrayOutputStream())
        val frame = ws.readFrame()
        assertTrue(frame is EmbeddedWebSocket.Frame.Binary)
        assertEquals(payload.toList(), (frame as EmbeddedWebSocket.Frame.Binary).bytes.toList())
    }

    @Test
    fun callStateMapperHandlesCoreStates() {
        assertEquals(CallState.RINGING, CallStateMapper.fromAndroidState(CallStateMapper.STATE_RINGING))
        assertEquals(CallState.ACTIVE, CallStateMapper.fromAndroidState(CallStateMapper.STATE_ACTIVE))
        assertEquals(
            CallState.AUDIO_PROCESSING,
            CallStateMapper.fromAndroidState(CallStateMapper.STATE_AUDIO_PROCESSING),
        )
        assertEquals(CallState.UNKNOWN, CallStateMapper.fromAndroidState(999))
    }
}
