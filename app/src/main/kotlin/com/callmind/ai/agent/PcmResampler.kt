package com.callmind.ai.agent

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor
import kotlin.math.roundToInt

/** Streaming linear resampler for mono signed 16-bit little-endian PCM. */
class PcmResampler(private val fromRate: Int, private val toRate: Int) {
    private var position = 0.0
    private var lastSample = 0

    fun reset() {
        position = 0.0
        lastSample = 0
    }

    fun process(pcmLeBytes: ByteArray): ByteArray {
        if (fromRate == toRate) return pcmLeBytes
        val sampleCount = pcmLeBytes.size / 2
        if (sampleCount == 0) return ByteArray(0)

        val input = ShortArray(sampleCount)
        ByteBuffer.wrap(pcmLeBytes, 0, sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(input)

        val step = fromRate.toDouble() / toRate.toDouble()
        val estimated = ((sampleCount - position) / step).toInt().coerceAtLeast(0) + 2
        val output = ShortArray(estimated)
        var outIndex = 0

        while (position < sampleCount) {
            val index = floor(position).toInt()
            val frac = position - index
            val a = if (index == 0) lastSample else input[index - 1].toInt()
            val b = input[index].toInt()
            val sample = (a + (b - a) * frac).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            if (outIndex < output.size) {
                output[outIndex++] = sample.toShort()
            }
            position += step
        }
        position -= sampleCount
        lastSample = input[sampleCount - 1].toInt()

        val result = ByteArray(outIndex * 2)
        ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(output, 0, outIndex)
        return result
    }

    companion object {
        /** Extracts rate from mime strings like `audio/pcm;rate=24000`, defaulting to 24000. */
        fun parseSampleRate(mimeType: String?, defaultRate: Int = 24_000): Int {
            if (mimeType.isNullOrBlank()) return defaultRate
            val match = Regex("""rate=(\d+)""").find(mimeType)
            return match?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 4_000..96_000 } ?: defaultRate
        }
    }
}
