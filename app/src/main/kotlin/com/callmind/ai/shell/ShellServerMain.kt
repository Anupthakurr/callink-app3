package com.callmind.ai.shell

import android.os.Process
import android.util.Log
import com.callmind.ai.audio.CallAudioEngine
import org.json.JSONObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.system.exitProcess

/**
 * Entry point for the shell-UID call-audio server launched by [ShellLauncher].
 * Listens on 127.0.0.1:<port> for line-delimited authenticated JSON commands.
 */
object ShellServerMain {
    private const val TAG = "CallMindShell"

    @JvmStatic
    fun main(args: Array<String>) {
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            Log.e(TAG, "uncaught exception on ${thread.name}", throwable)
            System.err.println("uncaught exception on ${thread.name}: ${throwable.stackTraceToString()}")
        }

        val port = args.getOrNull(0)?.toIntOrNull() ?: exitWith("missing port")
        val token = args.getOrNull(1) ?: exitWith("missing token")
        val version = args.getOrNull(2)?.toLongOrNull() ?: 0L

        val context = runCatching { ShellRuntime.install() }
            .onFailure {
                Log.e(TAG, "shell context unavailable", it)
                System.err.println("shell context warning: ${it.message}")
            }
            .getOrNull()
        val engine = CallAudioEngine(context)
        val server = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 8)
            }
        } catch (e: Exception) {
            exitWith("cannot bind 127.0.0.1:$port: $e")
        }
        Log.i(TAG, "listening on 127.0.0.1:$port uid=${Process.myUid()} version=$version")

        while (true) {
            val socket = server.accept()
            Thread({ serve(socket, token, version, engine) }, "shell-control").start()
        }
    }

    private fun serve(socket: Socket, token: String, version: Long, engine: CallAudioEngine) {
        socket.use {
            socket.soTimeout = 10_000
            val reader = socket.getInputStream().bufferedReader()
            val writer = socket.getOutputStream().bufferedWriter()
            val reply = runCatching {
                val request = JSONObject(reader.readLine() ?: return)
                if (request.optString("token") != token) return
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
            "start" -> engine.start(
                CallAudioEngine.Target(
                    callId = request.getString("callId"),
                    mediaUrl = request.getString("mediaUrl"),
                    token = request.getString("mediaToken"),
                ),
            )
            "stop" -> engine.stop(request.optString("callId").takeIf { it.isNotEmpty() })
            "exit" -> Thread {
                engine.stop()
                Thread.sleep(150)
                exitProcess(0)
            }.start()
            else -> return JSONObject().put("ok", false).put("error", "unknown op")
        }
        return ok
    }

    private fun exitWith(message: String): Nothing {
        Log.e(TAG, message)
        System.err.println(message)
        exitProcess(1)
    }
}
