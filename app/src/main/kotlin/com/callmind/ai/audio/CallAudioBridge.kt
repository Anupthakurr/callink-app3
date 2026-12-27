package com.callmind.ai.audio

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import com.callmind.ai.backend.CallMindBackend
import com.callmind.ai.shell.ShellClient
import com.callmind.ai.shell.ShellLauncher
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * App side of call audio: directs the shell-UID audio server to stream a call to the
 * embedded loopback WebSocket server running inside this same app.
 */
object CallAudioBridge {
    private const val TAG = "CallAudioBridge"

    enum class Status { SETUP_REQUIRED, STOPPED, READY }

    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "callaudio-lifecycle") }
    private val audioCmdWorker = Executors.newSingleThreadExecutor { Thread(it, "callaudio-cmd") }
    private val wifiWatcherRegistered = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    var onStatusChanged: ((Status, ShellLauncher.Result?) -> Unit)? = null

    fun initialize(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        registerWifiAutoRestart(ctx)
        worker.execute {
            if (ShellLauncher.isPaired(ctx)) {
                val res = ShellLauncher.ensureRunning(ctx)
                onStatusChanged?.invoke(status(ctx), res)
            }
        }
    }

    /**
     * Automatically restarts `callmind_shell` whenever Wi-Fi connects (e.g. after Android
     * stops Wireless debugging and kills its cgroup children on Wi-Fi disconnect).
     */
    private fun registerWifiAutoRestart(context: Context) {
        if (!wifiWatcherRegistered.compareAndSet(false, true)) return
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        runCatching {
            cm.registerNetworkCallback(
                request,
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        worker.schedule({
                            if (!ShellLauncher.isPaired(context)) return@schedule
                            val current = status(context)
                            if (current == Status.STOPPED) {
                                Log.i(TAG, "Wi-Fi available; auto-restarting call-audio helper")
                                val res = ShellLauncher.ensureRunning(context)
                                onStatusChanged?.invoke(status(context), res)
                            }
                        }, 1_500L, TimeUnit.MILLISECONDS)
                    }
                },
            )
        }.onFailure {
            wifiWatcherRegistered.set(false)
            Log.w(TAG, "could not register Wi-Fi auto-restart callback", it)
        }
    }

    /** Blocking (local socket); call off the main thread. */
    fun status(context: Context): Status = when {
        ShellClient(context).isRunning() -> Status.READY
        !ShellLauncher.isPaired(context) -> Status.SETUP_REQUIRED
        else -> Status.STOPPED
    }

    /** Checks status and, if paired & stopped, attempts one start; returns (Status, Result?). */
    fun checkAndEnsure(context: Context, onDone: (Status, ShellLauncher.Result?) -> Unit) {
        val ctx = context.applicationContext
        worker.execute {
            val current = status(ctx)
            if (current != Status.STOPPED) {
                onDone(current, if (current == Status.READY) ShellLauncher.Result.Running else null)
                return@execute
            }
            val result = ShellLauncher.ensureRunning(ctx)
            onDone(status(ctx), result)
        }
    }

    fun restart(context: Context, onDone: (Status, ShellLauncher.Result) -> Unit) {
        val ctx = context.applicationContext
        worker.execute {
            ShellClient(ctx).exit()
            Thread.sleep(200)
            val result = ShellLauncher.ensureRunning(ctx)
            onDone(status(ctx), result)
        }
    }

    /** Starts streaming call audio for [callId] to the embedded app media endpoint (prefers Binder socketpair FD). */
    fun startCallAudio(callId: String, mediaProviderAuthority: String? = null, onError: ((String) -> Unit)? = null) {
        val context = appContext ?: return
        audioCmdWorker.execute {
            // Fast path: talk directly to the already-running shell helper without blocking on
            // the synchronized ADB launcher (which may be busy or stalled during a restart).
            if (!ShellClient(context).isRunning()) {
                val launch = ShellLauncher.ensureRunning(context)
                if (launch != ShellLauncher.Result.Running) {
                    val reason = when (launch) {
                        ShellLauncher.Result.PairingRequired -> "Call audio not set up yet. Complete Wireless debugging setup first."
                        ShellLauncher.Result.NeedsWifi -> "Connect to Wi-Fi once to start the call-audio helper."
                        ShellLauncher.Result.WirelessDebuggingOff -> "Wireless debugging is off. Turn it on in Developer options."
                        is ShellLauncher.Result.Failed -> "Call-audio helper failed: ${launch.reason}"
                        ShellLauncher.Result.Running -> ""
                    }
                    Log.w(TAG, "call audio unavailable for $callId: $reason")
                    onError?.invoke(reason)
                    return@execute
                }
            }
            val mediaUrl = CallMindBackend.internalMediaUrl(callId)
            val token = CallMindBackend.internalToken()
            if (mediaUrl == null || token.isBlank()) {
                val msg = "Embedded loopback media server is not listening."
                Log.e(TAG, msg)
                onError?.invoke(msg)
                return@execute
            }
            val authority = mediaProviderAuthority ?: "${context.packageName}.mediapipe"
            val client = ShellClient(context)
            var reply = client.start(callId = callId, mediaUrl = mediaUrl, token = token, mediaProviderAuthority = authority)
            if (reply == null) {
                Log.w(TAG, "start $callId attempt 1 failed (${client.lastError}); retrying once")
                reply = client.start(callId = callId, mediaUrl = mediaUrl, token = token, mediaProviderAuthority = authority)
            }
            Log.i(TAG, "start $callId -> $reply")
            if (reply == null || !reply.optBoolean("ok", false)) {
                val err = reply?.optString("error").orEmpty().ifBlank {
                    client.lastError?.let { "shell audio server unreachable ($it)" }
                        ?: "shell audio server rejected start"
                }
                onError?.invoke(err)
            }
        }
    }

    fun stopCallAudio(callId: String) {
        val context = appContext ?: return
        audioCmdWorker.execute { ShellClient(context).stop(callId) }
    }
}
