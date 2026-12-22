package com.callmind.ai.audio

import android.content.Context
import android.util.Log
import com.callmind.ai.backend.CallMindBackend
import com.callmind.ai.shell.ShellClient
import com.callmind.ai.shell.ShellLauncher
import java.util.concurrent.Executors

/**
 * App side of call audio: directs the shell-UID audio server to stream a call to the
 * embedded loopback WebSocket server running inside this same app.
 */
object CallAudioBridge {
    private const val TAG = "CallAudioBridge"

    enum class Status { SETUP_REQUIRED, STOPPED, READY }

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "callaudio-bridge") }

    @Volatile
    private var appContext: Context? = null

    fun initialize(context: Context) {
        appContext = context.applicationContext
        worker.execute {
            if (ShellLauncher.isPaired(context.applicationContext)) {
                ShellLauncher.ensureRunning(context.applicationContext)
            }
        }
    }

    /** Blocking (local socket); call off the main thread. */
    fun status(context: Context): Status = when {
        ShellClient(context).isRunning() -> Status.READY
        !ShellLauncher.isPaired(context) -> Status.SETUP_REQUIRED
        else -> Status.STOPPED
    }

    fun restart(context: Context, onResult: (ShellLauncher.Result) -> Unit) {
        worker.execute {
            ShellClient(context).exit()
            Thread.sleep(300)
            onResult(ShellLauncher.ensureRunning(context.applicationContext))
        }
    }

    /** Starts streaming call audio for [callId] to the embedded loopback media endpoint. */
    fun startCallAudio(callId: String, onError: ((String) -> Unit)? = null) {
        val context = appContext ?: return
        worker.execute {
            val launch = ShellLauncher.ensureRunning(context)
            if (launch != ShellLauncher.Result.Running) {
                val reason = when (launch) {
                    ShellLauncher.Result.PairingRequired -> "Call audio not set up yet. Complete Wireless debugging setup first."
                    ShellLauncher.Result.NeedsWifi -> "Connect to Wi-Fi once to start the call-audio helper."
                    is ShellLauncher.Result.Failed -> "Call-audio helper failed: ${launch.reason}"
                    ShellLauncher.Result.Running -> ""
                }
                Log.w(TAG, "call audio unavailable for $callId: $reason")
                onError?.invoke(reason)
                return@execute
            }
            val mediaUrl = CallMindBackend.internalMediaUrl(callId)
            val token = CallMindBackend.internalToken()
            if (mediaUrl == null || token.isBlank()) {
                val msg = "Embedded loopback media server is not listening."
                Log.e(TAG, msg)
                onError?.invoke(msg)
                return@execute
            }
            val reply = ShellClient(context).start(callId = callId, mediaUrl = mediaUrl, token = token)
            Log.i(TAG, "start $callId -> $reply")
            if (reply == null || !reply.optBoolean("ok", false)) {
                val err = reply?.optString("error").orEmpty().ifBlank { "shell audio server rejected start" }
                onError?.invoke(err)
            }
        }
    }

    fun stopCallAudio(callId: String) {
        val context = appContext ?: return
        worker.execute { ShellClient(context).stop(callId) }
    }
}
