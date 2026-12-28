package com.callmind.ai.shell

import android.content.Context
import com.callmind.ai.security.KeystoreCrypto
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.Base64

/** App-side client for the shell-UID audio server's loopback control socket. Call off main thread. */
class ShellClient(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("shell_server", Context.MODE_PRIVATE)

    val version: Long = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
    val port: Int = DEFAULT_PORT

    val token: String
        get() {
            val raw = prefs.getString(KEY_TOKEN, null).orEmpty()
            var decoded = KeystoreCrypto.decrypt(raw, aad = TOKEN_AAD)
            if (decoded.isBlank()) {
                decoded = newToken()
                prefs.edit().putString(KEY_TOKEN, KeystoreCrypto.encrypt(decoded, aad = TOKEN_AAD)).apply()
            } else if (!KeystoreCrypto.isEncrypted(raw)) {
                prefs.edit().putString(KEY_TOKEN, KeystoreCrypto.encrypt(decoded, aad = TOKEN_AAD)).apply()
            }
            return decoded
        }

    fun ping(): JSONObject? = request(JSONObject().put("op", "ping"), readTimeoutMs = 2_500)
        ?.takeIf { it.optBoolean("ok") && it.optLong("version") == version }

    fun isRunning(): Boolean = ping() != null

    @Volatile
    var lastError: String? = null
        private set

    fun start(callId: String, mediaUrl: String, token: String, mediaProviderAuthority: String? = null): JSONObject? =
        request(
            JSONObject()
                .put("op", "start")
                .put("callId", callId)
                .put("mediaUrl", mediaUrl)
                .put("mediaToken", token)
                .apply {
                    if (!mediaProviderAuthority.isNullOrBlank()) put("mediaProvider", mediaProviderAuthority)
                },
            readTimeoutMs = 10_000,
        )

    fun stop(callId: String): JSONObject? = request(JSONObject().put("op", "stop").put("callId", callId))

    fun exit(): JSONObject? = request(JSONObject().put("op", "exit"))

    private fun request(body: JSONObject, readTimeoutMs: Int = 5_000): JSONObject? = runCatching {
        Socket().use { socket ->
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress("127.0.0.1", port), 2_000)
            socket.soTimeout = readTimeoutMs
            val writer = socket.getOutputStream().bufferedWriter()
            writer.write(body.put("token", token).toString())
            writer.newLine()
            writer.flush()
            val line = socket.getInputStream().bufferedReader().readLine()
            if (line == null) {
                lastError = "shell closed socket without replying"
                null
            } else {
                lastError = null
                JSONObject(line)
            }
        }
    }.getOrElse { err ->
        lastError = "${err.javaClass.simpleName}: ${err.message ?: "no detail"}"
        android.util.Log.w("ShellClient", "op=${body.optString("op")} failed: $lastError")
        null
    }

    private fun newToken(): String = ByteArray(24).also(SecureRandom()::nextBytes)
        .let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    private companion object {
        const val DEFAULT_PORT = 47_821
        const val KEY_TOKEN = "token"
        const val TOKEN_AAD = "shell_server_token"
    }
}
