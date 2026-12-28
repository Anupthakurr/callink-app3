package com.callmind.ai.shell

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.callmind.ai.BuildConfig
import io.github.muntashirakon.adb.AdbPairingRequiredException
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLProtocolException

/**
 * Starts the shell-UID audio server via this phone's own adbd (Wireless debugging),
 * needing no root, no PC, and no external helper app.
 */
object ShellLauncher {
    private const val TAG = "ShellLauncher"
    private const val CONNECT_TIMEOUT_MS = 6_000L
    private const val SHELL_CMD_TIMEOUT_MS = 8_000L
    private const val PROCESS_NAME = "callmind_shell"
    private const val TCP_PORT = 5555
    private const val LOOPBACK_TIMEOUT_MS = 1_500L
    private const val LOG_PATH = "/data/local/tmp/callmind_shell.log"
    private const val TOKEN_FILE_PATH = "/data/local/tmp/.callmind_tok"

    private val hiddenApiPrepared = AtomicBoolean(false)
    private val shellExecutor = Executors.newCachedThreadPool { Thread(it, "adb-shell-cmd").apply { isDaemon = true } }

    sealed interface Result {
        data object Running : Result
        data object PairingRequired : Result
        data object NeedsWifi : Result
        data object WirelessDebuggingOff : Result
        data class Failed(val reason: String) : Result
    }

    @Volatile
    var lastResult: Result? = null
        private set

    fun isPaired(context: Context): Boolean = prefs(context).getBoolean(KEY_PAIRED, false)

    fun clearPairing(context: Context) {
        prefs(context).edit().putBoolean(KEY_PAIRED, false).apply()
        runCatching { CallMindAdbManager.get(context).disconnect() }
        lastResult = Result.PairingRequired
    }

    fun pair(context: Context, port: Int, code: String) {
        prepare()
        check(CallMindAdbManager.get(context).pair("127.0.0.1", port, code.trim())) { "pairing rejected" }
        prefs(context).edit().putBoolean(KEY_PAIRED, true).apply()
        lastResult = null
    }

    @Synchronized
    fun ensureRunning(context: Context): Result {
        val first = launch(context)
        val result = if (first is Result.Failed && first.reason.contains("closed", ignoreCase = true)) {
            launch(context)
        } else {
            first
        }
        lastResult = result
        if (result != Result.Running) Log.w(TAG, "shell server not running: $result")
        return result
    }

    private fun launch(context: Context): Result {
        val client = ShellClient(context)
        if (client.isRunning()) return Result.Running
        if (!isPaired(context)) return Result.PairingRequired

        val adb = CallMindAdbManager.get(context)
        return try {
            prepare()
            // Always start from a clean ADB transport so zombie TLS sockets cannot stall openStream().
            runCatching { adb.disconnect() }
            if (!connectLoopback(adb)) {
                if (!isOnWifi(context)) return Result.NeedsWifi
                enableWirelessDebugging(context)
                if (!isWirelessDebuggingEnabled(context)) {
                    return Result.WirelessDebuggingOff
                }
                if (!connectWireless(context, adb)) {
                    return Result.Failed("Wireless debugging port not found. Toggle Wireless debugging off & on, then tap Start.")
                }
            }
            // Re-check before interrupting an already-healthy server launched concurrently.
            if (client.isRunning()) return Result.Running
            client.exit()
            Thread.sleep(150)
            writeTokenFile(adb, client.token)
            shell(adb, launchCommand(context, client))
            var running = false
            repeat(30) {
                if (client.isRunning()) {
                    running = true
                    return@repeat
                }
                Thread.sleep(200)
            }
            if (running) {
                // Best effort after the shell server is already live; never let a slow OEM `pm grant`
                // interrupt or delay launching callmind_shell.
                runCatching { grantSelfPermissions(adb) }
                return Result.Running
            }
            val shellLog = if (BuildConfig.DEBUG) {
                runCatching { shell(adb, "tail -n 12 $LOG_PATH 2>/dev/null") }.getOrDefault("").trim()
            } else {
                ""
            }
            val detail = if (shellLog.isNotEmpty()) shellLog else "shell server did not respond on 127.0.0.1:${client.port}"
            Result.Failed(detail)
        } catch (_: AdbPairingRequiredException) {
            prefs(context).edit().putBoolean(KEY_PAIRED, false).apply()
            Result.PairingRequired
        } catch (e: Exception) {
            Log.e(TAG, "launch failed", e)
            if (looksLikeUnpairedCertError(e)) {
                prefs(context).edit().putBoolean(KEY_PAIRED, false).apply()
                Result.PairingRequired
            } else {
                Result.Failed(e.message ?: e.javaClass.simpleName)
            }
        } finally {
            // Release the temporary ADB socket once callmind_shell (detached via setsid) is launched
            // so stale TLS connections never accumulate against adbd on Android 15 OEM builds.
            runCatching { adb.disconnect() }
        }
    }

    private fun connectWireless(context: Context, adb: CallMindAdbManager): Boolean {
        adb.isThrowOnUnauthorised = false
        adb.setTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)

        val tlsConnected = runCatching { adb.connectTls(context, CONNECT_TIMEOUT_MS) }
            .onFailure {
                if (it is AdbPairingRequiredException || looksLikeUnpairedCertError(it)) throw it
                Log.w(TAG, "connectTls failed: ${it.message}")
            }
            .getOrDefault(false)
        if (tlsConnected) return true

        // Fallback: direct sequential NsdManager discovery (handles multiple Android devices on Wi-Fi
        // and devices where adbd binds to the Wi-Fi interface rather than 127.0.0.1).
        val discovered = discoverTlsEndpoint(context, CONNECT_TIMEOUT_MS) ?: return false
        return adb.connect(discovered.first, discovered.second)
    }

    private fun discoverTlsEndpoint(context: Context, timeoutMs: Long): Pair<String, Int>? {
        val nsd = context.getSystemService(NsdManager::class.java) ?: return null
        val localIps = localInterfaceIps()
        val pending = ConcurrentLinkedQueue<NsdServiceInfo>()
        val resolving = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        var found: Pair<String, Int>? = null

        fun resolveNext() {
            if (latch.count == 0L || !resolving.compareAndSet(false, true)) return
            val next = pending.poll()
            if (next == null) {
                resolving.set(false)
                return
            }
            @Suppress("DEPRECATION")
            nsd.resolveService(
                next,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        resolving.set(false)
                        resolveNext()
                    }

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        val host = serviceInfo.host?.hostAddress?.substringBefore('%')
                        val port = serviceInfo.port
                        if (host != null && port > 0 && (host in localIps || host == "127.0.0.1")) {
                            found = host to port
                            latch.countDown()
                        }
                        resolving.set(false)
                        resolveNext()
                    }
                },
            )
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = latch.countDown()
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                pending.add(serviceInfo)
                resolveNext()
            }
        }

        return try {
            nsd.discoverServices("_adb-tls-connect._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            found
        } finally {
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
    }

    private fun localInterfaceIps(): Set<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .mapNotNull(InetAddress::getHostAddress)
            .map { it.substringBefore('%') }
            .toSet()
    }.getOrDefault(emptySet())

    /**
     * Streams the control token over ADB stdin into a 0600 temp file so the token never appears
     * in shell or app_process argv (/proc/<pid>/cmdline). ShellServerMain deletes it immediately.
     */
    private fun writeTokenFile(adb: CallMindAdbManager, token: String) {
        val future = shellExecutor.submit {
            val stream = adb.openStream("shell:umask 077; head -n 1 > $TOKEN_FILE_PATH")
            try {
                val out = stream.openOutputStream()
                out.write((token + "\n").toByteArray(Charsets.US_ASCII))
                out.flush()
                // Drain until `head -n 1` exits cleanly.
                val buf = ByteArray(256)
                val input = stream.openInputStream()
                while (input.read(buf) >= 0) { /* drain */ }
            } catch (e: java.io.IOException) {
                if (!stream.isClosed && e.message?.contains("closed", ignoreCase = true) != true) throw e
            } finally {
                runCatching { stream.close() }
            }
        }
        try {
            future.get(SHELL_CMD_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            runCatching { adb.disconnect() }
            throw java.io.IOException("Timed out writing shell control token")
        } catch (e: java.util.concurrent.ExecutionException) {
            throw (e.cause ?: e)
        }
    }

    private fun launchCommand(context: Context, client: ShellClient): String {
        val apk = context.applicationInfo.sourceDir
        val main = ShellServerMain::class.java.name
        val logMode = if (BuildConfig.DEBUG) "debug" else "release"
        val redirect = if (BuildConfig.DEBUG) "umask 077; >$LOG_PATH; " else ""
        val logTarget = if (BuildConfig.DEBUG) ">$LOG_PATH 2>&1" else ">/dev/null 2>&1"
        // Use pidof (exact argv[0] match) so we never self-kill the launching sh -c process
        // (toybox pkill -f matches the shell's own command line), and sleep briefly after &
        // so setsid detaches before adbd closes the pty.
        return "for p in \$(pidof $PROCESS_NAME 2>/dev/null); do kill -9 \"\$p\" 2>/dev/null; done; " +
            "sleep 0.2; $redirect" +
            "CLASSPATH='$apk' nohup setsid app_process /system/bin --nice-name=$PROCESS_NAME $main " +
            "${client.port} --token-file $TOKEN_FILE_PATH ${client.version} $logMode </dev/null $logTarget & " +
            "sleep 0.6"
    }

    /** adbd in classic TCP mode (if already enabled via USB), reachable over loopback. */
    private fun connectLoopback(adb: CallMindAdbManager): Boolean = try {
        adb.isThrowOnUnauthorised = true
        adb.setTimeout(LOOPBACK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        adb.connect("127.0.0.1", TCP_PORT)
    } catch (e: Exception) {
        Log.i(TAG, "no authorized adbd on 127.0.0.1:$TCP_PORT (${e.message})")
        false
    } finally {
        adb.isThrowOnUnauthorised = false
        adb.setTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    fun isOnWifi(context: Context): Boolean {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val caps = connectivity.getNetworkCapabilities(connectivity.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    fun isWirelessDebuggingEnabled(context: Context): Boolean = runCatching {
        Settings.Global.getInt(context.contentResolver, ADB_WIFI_ENABLED, 0) == 1
    }.getOrDefault(false)

    private fun grantSelfPermissions(adb: CallMindAdbManager) {
        shell(adb, "pm grant ${BuildConfig.APPLICATION_ID} ${Manifest.permission.WRITE_SECURE_SETTINGS}", timeoutMs = 4_000L, disconnectOnTimeout = false)
    }

    private fun enableWirelessDebugging(context: Context) {
        val granted = context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) return
        runCatching {
            if (Settings.Global.getInt(context.contentResolver, ADB_WIFI_ENABLED, 0) != 1) {
                Settings.Global.putInt(context.contentResolver, ADB_WIFI_ENABLED, 1)
                Thread.sleep(1_500)
            }
        }.onFailure { Log.w(TAG, "could not enable wireless debugging", it) }
    }

    private fun looksLikeUnpairedCertError(t: Throwable): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is AdbPairingRequiredException || cur is SSLHandshakeException || cur is SSLProtocolException) {
                val msg = cur.message.orEmpty()
                if (msg.contains("CERTIFICATE", ignoreCase = true) ||
                    msg.contains("protocol error", ignoreCase = true) ||
                    msg.contains("pairing", ignoreCase = true)
                ) {
                    return true
                }
            }
            cur = cur.cause
        }
        return false
    }

    private fun shell(
        adb: CallMindAdbManager,
        command: String,
        service: String = "shell:$command",
        timeoutMs: Long = SHELL_CMD_TIMEOUT_MS,
        disconnectOnTimeout: Boolean = true,
    ): String {
        val future = shellExecutor.submit<String> {
            val output = StringBuilder()
            val stream = adb.openStream(service)
            try {
                val buffer = ByteArray(4096)
                val input = stream.openInputStream()
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    output.append(String(buffer, 0, n))
                }
            } catch (e: java.io.IOException) {
                if (!stream.isClosed && e.message?.contains("closed", ignoreCase = true) != true) throw e
            } finally {
                runCatching { stream.close() }
            }
            output.toString()
        }
        val text = try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            if (disconnectOnTimeout) runCatching { adb.disconnect() }
            throw java.io.IOException("ADB shell command timed out after ${timeoutMs}ms")
        } catch (e: java.util.concurrent.ExecutionException) {
            throw (e.cause ?: e)
        }
        if (text.isNotBlank()) Log.i(TAG, "shell output: ${text.trim()}")
        return text
    }

    private fun prepare() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && hiddenApiPrepared.compareAndSet(false, true)) {
            HiddenApiBypass.addHiddenApiExemptions("L")
        }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("shell_server", Context.MODE_PRIVATE)

    private const val KEY_PAIRED = "paired"
    private const val ADB_WIFI_ENABLED = "adb_wifi_enabled"
}
