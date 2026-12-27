package com.callmind.ai.audio

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Framed binary IPC channel for shell-UID <-> app call audio.
 * Supports full-duplex kernel Unix socketpairs ([fromParcelFileDescriptor]) passed over Binder
 * so neither SELinux `unix_stream_socket { connectto }` nor OEM TCP loopback firewalls
 * (e.g. Vivo/iQOO `vivofirewall`) can interfere with 20 ms PCM audio streams.
 */
object LocalMediaChannel {
    const val TYPE_CALLER_PCM: Byte = 1
    const val TYPE_AGENT_PCM: Byte = 2
    const val TYPE_CONTROL_JSON: Byte = 3
    private const val MAX_PAYLOAD_BYTES = 256 * 1024

    class Connection internal constructor(
        rawInput: InputStream,
        rawOutput: OutputStream,
        private val closer: () -> Unit,
        val peerUid: Int = -1,
    ) : Closeable {
        constructor(socket: LocalSocket) : this(
            rawInput = socket.inputStream,
            rawOutput = socket.outputStream,
            closer = {
                try { socket.shutdownInput() } catch (_: Throwable) {}
                try { socket.shutdownOutput() } catch (_: Throwable) {}
                try { socket.close() } catch (_: Throwable) {}
            },
            peerUid = try { socket.peerCredentials.uid } catch (_: Throwable) { -1 },
        )

        private val input = DataInputStream(rawInput)
        private val output = DataOutputStream(rawOutput)
        private val writeLock = Any()
        private val closed = AtomicBoolean(false)

        val isClosed: Boolean
            get() = closed.get()

        fun sendFrame(type: Byte, payload: ByteArray): Boolean {
            if (isClosed || payload.size > MAX_PAYLOAD_BYTES) return false
            return try {
                synchronized(writeLock) {
                    output.writeByte(type.toInt())
                    output.writeInt(payload.size)
                    if (payload.isNotEmpty()) output.write(payload)
                    output.flush()
                }
                true
            } catch (_: IOException) {
                close()
                false
            }
        }

        fun sendControl(jsonText: String): Boolean =
            sendFrame(TYPE_CONTROL_JSON, jsonText.toByteArray(Charsets.UTF_8))

        /** Returns `(type, payload)` or `null` on clean EOF / close. */
        fun readFrame(): Pair<Byte, ByteArray>? {
            if (isClosed) return null
            return try {
                val type = input.readByte()
                val length = input.readInt()
                if (length < 0 || length > MAX_PAYLOAD_BYTES) {
                    throw IOException("Invalid LocalMediaChannel frame size: $length")
                }
                val bytes = ByteArray(length)
                if (length > 0) input.readFully(bytes)
                type to bytes
            } catch (_: EOFException) {
                close()
                null
            } catch (_: IOException) {
                close()
                null
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            closer()
        }
    }

    /** Wraps one end of a `ParcelFileDescriptor.createSocketPair()` without double-closing the FD. */
    fun fromParcelFileDescriptor(pfd: ParcelFileDescriptor): Connection = Connection(
        rawInput = FileInputStream(pfd.fileDescriptor),
        rawOutput = FileOutputStream(pfd.fileDescriptor),
        closer = {
            runCatching { Os.shutdown(pfd.fileDescriptor, OsConstants.SHUT_RDWR) }
            runCatching { pfd.close() }
        },
    )

    fun connect(name: String, timeoutMs: Int = 5_000): Connection {
        val sock = LocalSocket(LocalSocket.SOCKET_STREAM)
        return try {
            // Note: on Android, LocalSocket has no FD until connect() returns; calling setSoTimeout()
            // beforehand throws IOException("socket not created"). Also connect(addr, timeout) throws
            // UnsupportedOperationException on AOSP, so call the single-arg overload.
            sock.connect(LocalSocketAddress(name, LocalSocketAddress.Namespace.ABSTRACT))
            sock.soTimeout = 0
            Connection(sock)
        } catch (e: IOException) {
            runCatching { sock.close() }
            throw e
        }
    }

    fun openServer(name: String): LocalServerSocket = LocalServerSocket(name)
}
