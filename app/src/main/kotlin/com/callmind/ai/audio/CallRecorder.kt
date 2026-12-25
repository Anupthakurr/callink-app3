package com.callmind.ai.audio

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Two-way call recorder that captures caller (downlink) and AI (uplink) 16 kHz mono s16le PCM
 * chunks to a lightweight temp log, then mixes them sample-accurately into a standard WAV file
 * with saturating Int16 addition (zero drift, handles barge-in & bursty AI frames).
 */
class CallRecorder(
    private val outputDir: File,
    val callId: String,
    private val sampleRate: Int = MediaStream.SAMPLE_RATE,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    data class RecordingResult(val file: File, val durationMs: Long, val sizeBytes: Long)

    private val lock = Any()
    private val startedAtMs = clockMs()
    private var agentCursorSample = 0L
    private var callerCursorSample = 0L
    private var hasAudio = false
    private var closed = false

    private val mixFile: File
    private val wavFile: File
    private val out: DataOutputStream

    init {
        if (!outputDir.exists()) outputDir.mkdirs()
        val safeId = callId.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        mixFile = File(outputDir, "$safeId.mix")
        wavFile = File(outputDir, "$safeId.wav")
        out = DataOutputStream(BufferedOutputStream(FileOutputStream(mixFile)))
    }

    fun recordCaller(pcm16kLe: ByteArray) {
        if (pcm16kLe.size < 2) return
        synchronized(lock) {
            if (closed) return
            val sampleCount = pcm16kLe.size / 2
            val nowSample = elapsedSamples()
            // Keep contiguous speech smooth while respecting real pauses (>200 ms gap).
            val startSample = if (nowSample > callerCursorSample + sampleRate / 5) nowSample else callerCursorSample
            callerCursorSample = startSample + sampleCount
            writeChunk(TRACK_CALLER, startSample, pcm16kLe, sampleCount * 2)
        }
    }

    fun recordAgent(pcm16kLe: ByteArray) {
        if (pcm16kLe.size < 2) return
        synchronized(lock) {
            if (closed) return
            val sampleCount = pcm16kLe.size / 2
            val nowSample = elapsedSamples()
            // AI frames often arrive faster than real time; queue sequentially behind agentCursorSample.
            val startSample = maxOf(nowSample, agentCursorSample)
            agentCursorSample = startSample + sampleCount
            writeChunk(TRACK_AGENT, startSample, pcm16kLe, sampleCount * 2)
        }
    }

    /** Caller barged in: drop unplayed queued AI cursor time so future AI speech aligns with now. */
    fun clearAgentQueue() {
        synchronized(lock) {
            if (closed) return
            agentCursorSample = elapsedSamples()
        }
    }

    fun finish(): RecordingResult? {
        synchronized(lock) {
            if (closed) return null
            closed = true
            runCatching { out.flush() }
            runCatching { out.close() }
            if (!hasAudio) {
                runCatching { mixFile.delete() }
                return null
            }
        }
        return try {
            val totalSamples = mixToWav(mixFile, wavFile, sampleRate)
            mixFile.delete()
            if (totalSamples <= 0L) {
                wavFile.delete()
                null
            } else {
                val durationMs = (totalSamples * 1000L) / sampleRate
                RecordingResult(wavFile, durationMs, wavFile.length())
            }
        } catch (_: Throwable) {
            runCatching { mixFile.delete() }
            runCatching { wavFile.delete() }
            null
        }
    }

    private fun elapsedSamples(): Long {
        val elapsedMs = (clockMs() - startedAtMs).coerceAtLeast(0L)
        return (elapsedMs * sampleRate) / 1000L
    }

    private fun writeChunk(track: Int, startSample: Long, bytes: ByteArray, evenLen: Int) {
        hasAudio = true
        out.writeByte(track)
        out.writeLong(startSample)
        out.writeInt(evenLen)
        out.write(bytes, 0, evenLen)
    }

    companion object {
        private const val TRACK_CALLER = 0
        private const val TRACK_AGENT = 1
        private const val WAV_HEADER_SIZE = 44
        private const val MAX_SAMPLES = 16_000L * 60L * 35L // 35 min safety cap

        internal fun mixToWav(mixFile: File, wavFile: File, sampleRate: Int): Long {
            val tempWav = File(wavFile.parentFile, "${wavFile.name}.tmp")
            var maxSampleWritten = 0L

            RandomAccessFile(tempWav, "rw").use { raf ->
                raf.setLength(0L)
                raf.write(ByteArray(WAV_HEADER_SIZE))

                DataInputStream(BufferedInputStream(FileInputStream(mixFile))).use { input ->
                    val existing = ByteArray(4096)
                    val chunkBuf = ByteArray(4096)
                    while (true) {
                        val track = try {
                            input.readUnsignedByte()
                        } catch (_: EOFException) {
                            break
                        }
                        if (track != TRACK_CALLER && track != TRACK_AGENT) break
                        val startSample = input.readLong().coerceAtLeast(0L)
                        val byteLen = input.readInt()
                        if (byteLen <= 0 || byteLen > 1024 * 1024) break
                        val chunk = if (byteLen <= chunkBuf.size) chunkBuf else ByteArray(byteLen)
                        input.readFully(chunk, 0, byteLen)

                        if (startSample >= MAX_SAMPLES) continue
                        val sampleCount = minOf((byteLen / 2).toLong(), MAX_SAMPLES - startSample).toInt()
                        val useBytes = sampleCount * 2
                        val filePos = WAV_HEADER_SIZE + startSample * 2L

                        val currentLen = raf.length()
                        if (filePos > currentLen) {
                            // Zero-pad silence gap so WAV stays contiguous.
                            raf.seek(currentLen)
                            var gap = filePos - currentLen
                            val zeros = ByteArray(minOf(gap, 8192L).toInt())
                            while (gap > 0) {
                                val step = minOf(gap, zeros.size.toLong()).toInt()
                                raf.write(zeros, 0, step)
                                gap -= step
                            }
                        }

                        if (filePos < currentLen) {
                            val overlapBytes = minOf(useBytes.toLong(), currentLen - filePos).toInt()
                            val oldBuf = if (overlapBytes <= existing.size) existing else ByteArray(overlapBytes)
                            raf.seek(filePos)
                            raf.readFully(oldBuf, 0, overlapBytes)
                            val mixed = ByteArray(useBytes)
                            System.arraycopy(chunk, 0, mixed, 0, useBytes)
                            val overlapSamples = overlapBytes / 2
                            val oldShorts = ByteBuffer.wrap(oldBuf, 0, overlapBytes).order(ByteOrder.LITTLE_ENDIAN)
                            val newShorts = ByteBuffer.wrap(mixed, 0, useBytes).order(ByteOrder.LITTLE_ENDIAN)
                            for (i in 0 until overlapSamples) {
                                val a = oldShorts.getShort(i * 2).toInt()
                                val b = newShorts.getShort(i * 2).toInt()
                                val sum = (a + b).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                                newShorts.putShort(i * 2, sum.toShort())
                            }
                            raf.seek(filePos)
                            raf.write(mixed, 0, useBytes)
                        } else {
                            raf.seek(filePos)
                            raf.write(chunk, 0, useBytes)
                        }

                        val endSample = startSample + sampleCount
                        if (endSample > maxSampleWritten) maxSampleWritten = endSample
                    }
                }

                val dataSize = maxSampleWritten * 2L
                writeWavHeader(raf, dataSize, sampleRate)
            }

            if (wavFile.exists()) wavFile.delete()
            if (!tempWav.renameTo(wavFile)) {
                tempWav.copyTo(wavFile, overwrite = true)
                tempWav.delete()
            }
            return maxSampleWritten
        }

        private fun writeWavHeader(raf: RandomAccessFile, dataSize: Long, sampleRate: Int) {
            val header = ByteBuffer.allocate(WAV_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            val byteRate = sampleRate * 2
            header.put("RIFF".toByteArray(Charsets.US_ASCII))
            header.putInt((36L + dataSize).toInt())
            header.put("WAVE".toByteArray(Charsets.US_ASCII))
            header.put("fmt ".toByteArray(Charsets.US_ASCII))
            header.putInt(16) // PCM fmt chunk size
            header.putShort(1) // PCM format
            header.putShort(1) // mono
            header.putInt(sampleRate)
            header.putInt(byteRate)
            header.putShort(2) // block align
            header.putShort(16) // bits per sample
            header.put("data".toByteArray(Charsets.US_ASCII))
            header.putInt(dataSize.toInt())
            raf.seek(0L)
            raf.write(header.array())
        }

        fun formatDuration(durationMs: Long): String {
            val totalSec = (durationMs / 1000L).coerceAtLeast(0L)
            return "%d:%02d".format(totalSec / 60L, totalSec % 60L)
        }

        fun formatSize(bytes: Long): String = when {
            bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
            bytes >= 1024L -> "%d KB".format(bytes / 1024L)
            else -> "$bytes B"
        }
    }
}
