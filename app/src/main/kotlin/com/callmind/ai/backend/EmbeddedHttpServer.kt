package com.callmind.ai.backend

import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight zero-dependency HTTP/1.1 + WebSocket server running directly inside the Android app.
 * Handles both:
 *   1. Internal loopback call-audio WebSocket (`/v1/device-media?callId=...`) for the shell-UID server
 *   2. Optional on-device REST API + mini browser console (`/`, `/health`, `/v1/...`)
 */
class EmbeddedHttpServer(
    private val bindHost: String,
    private val preferredPort: Int,
    private val allowEphemeralFallback: Boolean,
    private val handler: RequestHandler,
) {
    data class HttpRequest(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val body: String,
    )

    data class HttpResponse(
        val status: Int,
        val contentType: String = "application/json; charset=utf-8",
        val body: String,
    ) {
        companion object {
            fun json(status: Int, obj: JSONObject) = HttpResponse(status, "application/json; charset=utf-8", obj.toString())
            fun error(status: Int, code: String, message: String) = json(
                status,
                JSONObject().put("error", JSONObject().put("code", code).put("message", message)),
            )
            fun html(content: String) = HttpResponse(200, "text/html; charset=utf-8", content)
        }
    }

    interface RequestHandler {
        fun handleHttp(req: HttpRequest): HttpResponse
        fun authorizeWebSocket(req: HttpRequest): Boolean = true
        fun acceptWebSocket(req: HttpRequest, ws: EmbeddedWebSocket): Boolean
    }

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val workers = ThreadPoolExecutor(
        2,
        8,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(16),
    )

    @Volatile
    var actualPort: Int = -1
        private set

    fun isRunning(): Boolean = running.get() && actualPort > 0

    @Synchronized
    fun start(): Boolean {
        if (running.get()) return true
        val address = InetAddress.getByName(bindHost)
        val socket = runCatching { ServerSocket(preferredPort, 16, address) }
            .recoverCatching {
                if (allowEphemeralFallback) ServerSocket(0, 16, address) else throw it
            }
            .onFailure { Log.e(TAG, "failed to bind $bindHost:$preferredPort", it) }
            .getOrNull() ?: return false
        serverSocket = socket
        actualPort = socket.localPort
        running.set(true)
        acceptThread = Thread({
            while (running.get()) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                try {
                    workers.execute { serveClient(client) }
                } catch (_: RejectedExecutionException) {
                    runCatching { client.close() }
                }
            }
        }, "cm-http-$actualPort").apply { start() }
        Log.i(TAG, "listening on $bindHost:$actualPort")
        return true
    }

    @Synchronized
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        actualPort = -1
        acceptThread?.interrupt()
        acceptThread = null
        workers.shutdownNow()
    }

    private fun serveClient(socket: Socket) {
        socket.use { sock ->
            runCatching {
                sock.soTimeout = 60_000
                val input = sock.getInputStream()
                val output = sock.getOutputStream()
                val req = try {
                    parseRequest(input) ?: return
                } catch (e: BodyTooLargeException) {
                    writeHttpResponse(
                        output,
                        HttpResponse.error(413, "PAYLOAD_TOO_LARGE", e.message ?: "Request body too large"),
                    )
                    return
                }
                val isUpgrade = req.headers["upgrade"].equals("websocket", ignoreCase = true)
                val wsKey = req.headers["sec-websocket-key"]
                if (isUpgrade && !wsKey.isNullOrBlank()) {
                    if (!handler.authorizeWebSocket(req)) {
                        writeHttpResponse(output, HttpResponse.error(401, "UNAUTHORIZED", "invalid credentials"))
                        return
                    }
                    sock.soTimeout = 0 // long-lived audio stream
                    runCatching { sock.tcpNoDelay = true }
                    handleWebSocketUpgrade(req, wsKey, sock, input, output)
                } else {
                    val response = runCatching { handler.handleHttp(req) }
                        .getOrElse {
                            Log.e(TAG, "HTTP handler error on ${req.method} ${req.path}", it)
                            HttpResponse.error(500, "INTERNAL_ERROR", it.message ?: "internal error")
                        }
                    writeHttpResponse(output, response)
                }
            }
        }
    }

    private fun handleWebSocketUpgrade(
        req: HttpRequest,
        wsKey: String,
        socket: Socket,
        input: InputStream,
        output: OutputStream,
    ) {
        val accept = EmbeddedWebSocket.computeAcceptKey(wsKey)
        val response = buildString {
            append("HTTP/1.1 101 Switching Protocols\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Accept: ").append(accept).append("\r\n\r\n")
        }
        output.write(response.toByteArray(Charsets.US_ASCII))
        output.flush()
        val ws = EmbeddedWebSocket(input, output, onClose = { runCatching { socket.close() } })
        val accepted = handler.acceptWebSocket(req, ws)
        if (!accepted) {
            ws.close()
        }
    }

    private fun parseRequest(input: InputStream): HttpRequest? {
        val requestLine = readAsciiLine(input) ?: return null
        if (requestLine.isEmpty()) return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) return null
        val method = parts[0].uppercase()
        val rawTarget = parts[1]
        val qIdx = rawTarget.indexOf('?')
        val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
        val query = if (qIdx >= 0) parseQuery(rawTarget.substring(qIdx + 1)) else emptyMap()

        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readAsciiLine(input) ?: return null
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
        }

        val rawLength = headers["content-length"]?.toLongOrNull() ?: 0L
        if (rawLength < 0L) {
            throw BodyTooLargeException("Invalid negative Content-Length.")
        }
        if (rawLength > MAX_BODY_BYTES.toLong()) {
            throw BodyTooLargeException("Upload body exceeds ${MAX_BODY_BYTES / (1024 * 1024)} MB limit.")
        }
        val contentLength = rawLength.toInt()
        val body = if (contentLength > 0) {
            val buf = ByteArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = input.read(buf, read, contentLength - read)
                if (n < 0) break
                read += n
            }
            buf.copyOf(read).toString(Charsets.UTF_8)
        } else {
            ""
        }

        return HttpRequest(method, path, query, headers, body)
    }

    /** Reads byte-by-byte so WebSocket frames immediately following `\r\n\r\n` are never swallowed. */
    private fun readAsciiLine(input: InputStream): String? {
        val out = ByteArrayOutputStream(64)
        var gotAny = false
        while (out.size() < MAX_HEADER_LINE_BYTES) {
            val b = input.read()
            if (b < 0) return if (gotAny) out.toString("US-ASCII") else null
            gotAny = true
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
        }
        return out.toString("US-ASCII")
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (pair in raw.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val key = decodeUrl(if (eq >= 0) pair.substring(0, eq) else pair)
            val value = if (eq >= 0) decodeUrl(pair.substring(eq + 1)) else ""
            map[key] = value
        }
        return map
    }

    private fun decodeUrl(value: String): String =
        runCatching { URLDecoder.decode(value, Charsets.UTF_8.name()) }.getOrDefault(value)

    private fun writeHttpResponse(output: OutputStream, response: HttpResponse) {
        val bodyBytes = response.body.toByteArray(Charsets.UTF_8)
        val reason = when (response.status) {
            200 -> "OK"
            201 -> "Created"
            202 -> "Accepted"
            204 -> "No Content"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            409 -> "Conflict"
            413 -> "Payload Too Large"
            415 -> "Unsupported Media Type"
            else -> "OK"
        }
        val header = buildString {
            append("HTTP/1.1 ").append(response.status).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(response.contentType).append("\r\n")
            append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        if (bodyBytes.isNotEmpty()) output.write(bodyBytes)
        output.flush()
    }

    private class BodyTooLargeException(message: String) : RuntimeException(message)

    private companion object {
        const val TAG = "EmbeddedHttpServer"
        const val MAX_HEADER_LINE_BYTES = 8192
        const val MAX_BODY_BYTES = 16 * 1024 * 1024 // 16 MB for base64 document uploads
    }
}
