package com.callmind.ai.backend

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64

/**
 * Minimal RFC 6455 server-side WebSocket helper for the embedded loopback media bridge.
 * Supports text, binary, ping/pong, close, 7/16/64-bit payload lengths, and fragmentation.
 */
class EmbeddedWebSocket(
    private val input: InputStream,
    private val output: OutputStream,
    private val onClose: () -> Unit = {},
) {
    sealed interface Frame {
        data class Text(val text: String) : Frame
        data class Binary(val bytes: ByteArray) : Frame
        data object Closed : Frame
    }

    private val writeLock = Any()

    @Volatile
    private var closed = false

    fun readFrame(): Frame? {
        var fragOpcode = -1
        val fragBuffer = ByteArrayOutputStream()

        while (!closed) {
            val b0 = input.read()
            if (b0 < 0) return Frame.Closed
            val b1 = input.read()
            if (b1 < 0) return Frame.Closed

            val fin = (b0 and 0x80) != 0
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var length = (b1 and 0x7F).toLong()

            if (length == 126L) {
                val hi = readByteOrEof()
                val lo = readByteOrEof()
                length = ((hi shl 8) or lo).toLong()
            } else if (length == 127L) {
                length = 0L
                repeat(8) {
                    length = (length shl 8) or readByteOrEof().toLong()
                }
            }
            if (length < 0 || length > MAX_FRAME_BYTES) {
                close()
                throw IOException("WebSocket frame too large: $length")
            }

            val mask = if (masked) ByteArray(4) { readByteOrEof().toByte() } else null
            val payload = readExact(length.toInt())
            if (mask != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
                }
            }

            when (opcode) {
                OPCODE_CLOSE -> {
                    runCatching { writeRawFrame(OPCODE_CLOSE, ByteArray(0)) }
                    close()
                    return Frame.Closed
                }
                OPCODE_PING -> {
                    runCatching { writeRawFrame(OPCODE_PONG, payload) }
                }
                OPCODE_PONG -> Unit
                OPCODE_CONT -> {
                    if (fragOpcode < 0) continue
                    fragBuffer.write(payload)
                    if (fin) {
                        val assembled = fragBuffer.toByteArray()
                        val op = fragOpcode
                        fragOpcode = -1
                        fragBuffer.reset()
                        return if (op == OPCODE_TEXT) Frame.Text(assembled.toString(Charsets.UTF_8))
                        else Frame.Binary(assembled)
                    }
                }
                OPCODE_TEXT, OPCODE_BINARY -> {
                    if (!fin) {
                        fragOpcode = opcode
                        fragBuffer.reset()
                        fragBuffer.write(payload)
                    } else {
                        return if (opcode == OPCODE_TEXT) Frame.Text(payload.toString(Charsets.UTF_8))
                        else Frame.Binary(payload)
                    }
                }
            }
        }
        return Frame.Closed
    }

    fun sendText(text: String): Boolean = send(OPCODE_TEXT, text.toByteArray(Charsets.UTF_8))

    fun sendBinary(bytes: ByteArray): Boolean = send(OPCODE_BINARY, bytes)

    fun close() {
        if (closed) return
        closed = true
        runCatching { writeRawFrame(OPCODE_CLOSE, ByteArray(0)) }
        runCatching { output.flush() }
        onClose()
    }

    private fun send(opcode: Int, payload: ByteArray): Boolean {
        if (closed) return false
        return runCatching {
            writeRawFrame(opcode, payload)
            true
        }.getOrElse {
            close()
            false
        }
    }

    private fun writeRawFrame(opcode: Int, payload: ByteArray) {
        synchronized(writeLock) {
            output.write(0x80 or (opcode and 0x0F))
            val len = payload.size
            when {
                len < 126 -> output.write(len)
                len <= 65535 -> {
                    output.write(126)
                    output.write((len ushr 8) and 0xFF)
                    output.write(len and 0xFF)
                }
                else -> {
                    output.write(127)
                    val l = len.toLong()
                    for (shift in 56 downTo 0 step 8) {
                        output.write(((l ushr shift) and 0xFF).toInt())
                    }
                }
            }
            if (payload.isNotEmpty()) output.write(payload)
            output.flush()
        }
    }

    private fun readByteOrEof(): Int {
        val b = input.read()
        if (b < 0) throw EOFException("Unexpected EOF in WebSocket frame")
        return b
    }

    private fun readExact(size: Int): ByteArray {
        val buf = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val n = input.read(buf, offset, size - offset)
            if (n < 0) throw EOFException("Unexpected EOF reading WebSocket payload")
            offset += n
        }
        return buf
    }

    companion object {
        private const val OPCODE_CONT = 0x0
        private const val OPCODE_TEXT = 0x1
        private const val OPCODE_BINARY = 0x2
        private const val OPCODE_CLOSE = 0x8
        private const val OPCODE_PING = 0x9
        private const val OPCODE_PONG = 0xA
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val MAX_FRAME_BYTES = 1024 * 1024

        fun computeAcceptKey(secWebSocketKey: String): String {
            val sha1 = MessageDigest.getInstance("SHA-1")
                .digest((secWebSocketKey.trim() + WS_GUID).toByteArray(Charsets.US_ASCII))
            return Base64.getEncoder().encodeToString(sha1)
        }
    }
}
