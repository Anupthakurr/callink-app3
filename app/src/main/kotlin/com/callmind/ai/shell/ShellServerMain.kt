package com.callmind.ai.shell

import android.os.Process
import android.util.Log
import com.callmind.ai.audio.CallAudioEngine
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.Executors
import kotlin.system.exitProcess

/**
 * Entry point for the shell-UID call-audio server launched by [ShellLauncher].
 * Listens on 127.0.0.1:<port> for line-delimited authenticated JSON commands.
 */
object ShellServerMain {
    private const val TAG = "CallMindShell"
    private val controlPool = Executors.newFixedThreadPool(4)

    @Volatile
    private var debugLogsEnabled = false

    @JvmStatic
    fun main(args: Array<String>) {
        // Parse: <port> --token-file <path> <version> [debug|release]
        val port = args.getOrNull(0)?.toIntOrNull() ?: exitWith("missing port")
        val (token, version, mode) = if (args.getOrNull(1) == "--token-file") {
            val filePath = args.getOrNull(2) ?: exitWith("missing token file")
            val tok = readAndDeleteTokenFile(filePath)
            Triple(tok, args.getOrNull(3)?.toLongOrNull() ?: 0L, args.getOrNull(4).orEmpty())
        } else {
            Triple(args.getOrNull(1) ?: exitWith("missing token"), args.getOrNull(2)?.toLongOrNull() ?: 0L, args.getOrNull(3).orEmpty())
        }
        if (token.isBlank()) exitWith("empty token")
        debugLogsEnabled = mode == "debug"

        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            Log.e(TAG, "uncaught exception on ${thread.name}", throwable)
            if (debugLogsEnabled) {
                logLine("uncaught exception on ${thread.name}: ${throwable.stackTraceToString()}")
            }
        }
        Runtime.getRuntime().addShutdownHook(
            Thread({ logLine("shutdown hook invoked (pid=${Process.myPid()})") }, "shell-shutdown"),
        )

        logLine("starting uid=${Process.myUid()} pid=${Process.myPid()} port=$port version=$version")

        val context = runCatching { ShellRuntime.install() }
            .onFailure {
                Log.e(TAG, "shell context unavailable", it)
                logLine("shell context warning: ${it.message}")
            }
            .getOrNull()
        val engine = CallAudioEngine(context, onLog = ::logLine)
        val server = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 8)
            }
        } catch (e: Exception) {
            exitWith("cannot bind 127.0.0.1:$port: $e")
        }
        Log.i(TAG, "listening on 127.0.0.1:$port uid=${Process.myUid()} version=$version")
        logLine("listening on 127.0.0.1:$port")

        while (true) {
            val socket = server.accept()
            controlPool.execute { serve(socket, token, version, engine) }
        }
    }

    private fun readAndDeleteTokenFile(path: String): String {
        val file = File(path)
        return try {
            file.readText(Charsets.US_ASCII).lineSequence().firstOrNull()?.trim().orEmpty()
        } finally {
            runCatching { file.delete() }
        }
    }

    private fun serve(socket: Socket, token: String, version: Long, engine: CallAudioEngine) {
        socket.use {
            socket.soTimeout = 10_000
            val reader = socket.getInputStream().bufferedReader()
            val writer = socket.getOutputStream().bufferedWriter()
            val expected = token.toByteArray(Charsets.UTF_8)
            val reply = runCatching {
                val request = JSONObject(reader.readLine() ?: return)
                val supplied = request.optString("token").toByteArray(Charsets.UTF_8)
                if (!MessageDigest.isEqual(supplied, expected)) return
                handle(request, version, engine)
            }.getOrElse { JSONObject().put("ok", false).put("error", it.message ?: it.toString()) }
            writer.write(reply.toString())
            writer.newLine()
            writer.flush()
        }
    }

    private fun handle(request: JSONObject, version: Long, engine: CallAudioEngine): JSONObject {
        val ok = JSONObject().put("ok", true)
        when (request.getString("op")) {
            "ping" -> ok.put("uid", Process.myUid()).put("version", version).put("callId", engine.activeCallId())
            "start" -> {
                val callId = request.getString("callId")
                logLine("start callId=$callId")
                engine.start(
                    CallAudioEngine.Target(
                        callId = callId,
                        mediaUrl = request.getString("mediaUrl"),
                        token = request.getString("mediaToken"),
                        mediaProviderAuthority = request.optString("mediaProvider").takeIf { it.isNotBlank() },
                    ),
                )
            }
            "stop" -> {
                val callId = request.optString("callId").takeIf { it.isNotEmpty() }
                logLine("stop callId=${callId ?: "all"}")
                engine.stop(callId)
            }
            "exit" -> {
                logLine("exit requested")
                Thread {
                    engine.stop()
                    Thread.sleep(150)
                    exitProcess(0)
                }.start()
            }
            else -> return JSONObject().put("ok", false).put("error", "unknown op")
        }
        return ok
    }

    private fun logLine(message: String) {
        if (!debugLogsEnabled) return
        System.out.println("${Instant.now()} $message")
        System.out.flush()
    }

    private fun exitWith(message: String): Nothing {
        Log.e(TAG, message)
        logLine("FATAL: $message")
        exitProcess(1)
    }
}
