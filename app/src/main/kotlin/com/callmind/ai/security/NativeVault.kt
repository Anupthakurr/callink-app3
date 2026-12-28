package com.callmind.ai.security

import android.content.Context
import com.callmind.ai.BuildConfig
import java.util.concurrent.ConcurrentHashMap

/**
 * Native C string vault and anti-rebrand integrity bridge (`libgcsec.so`).
 * Sensitive strings (WS endpoint, hidden reflection names, system prompts, and brand/cert checks)
 * are decrypted on demand from stripped native code rather than sitting plaintext in DEX.
 */
object NativeVault {
    const val MAGIC_OK: Int = 0x5A3C91E7

    const val ID_GEMINI_WS_BASE = 0
    const val ID_ENTER_BG_AUDIO = 1
    const val ID_EXIT_BG_AUDIO = 2
    const val ID_TELECOM_CALL_SIG = 3
    const val ID_GET_DEVICES_STATIC = 4
    const val ID_GET_PROVIDER_EXT = 5
    const val ID_REMOVE_PROVIDER_EXT = 6
    const val ID_REMOVE_PROVIDER_EXT_USER = 7
    const val ID_OPEN_MEDIA_CHANNEL = 8
    const val ID_SHELL_PACKAGE = 9
    const val ID_EXPECTED_PKG = 10
    const val ID_EXPECTED_LABEL = 11
    const val ID_CALLMIND_SHELL = 18
    const val ID_LOOPBACK_IP = 19
    const val ID_PROMPT_IN_CUSTOM = 21
    const val ID_PROMPT_IN = 22
    const val ID_PROMPT_OUT = 23
    const val ID_PROMPT_SALES = 24
    const val ID_KB_BLOCK = 25
    const val ID_LANG_AUTO = 26
    const val ID_LANG_LOCK = 27
    const val ID_COMMON_RULES = 28

    @Volatile
    private var loaded: Boolean = false

    @Volatile
    private var loadAttempted: Boolean = false

    @Volatile
    private var testProvider: ((Int) -> String)? = null

    @Volatile
    private var lastNativeToken: Int = 0

    private val cache = ConcurrentHashMap<Int, String>()

    init {
        ensureLoaded()
    }

    /** Installed exclusively from JVM unit tests (never packaged in app APKs). */
    fun installTestProvider(provider: (Int) -> String) {
        testProvider = provider
        cache.clear()
        lastNativeToken = MAGIC_OK
    }

    private fun ensureLoaded(): Boolean {
        if (loaded) return true
        if (loadAttempted) return loaded
        loadAttempted = true
        loaded = try {
            System.loadLibrary("gcsec")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
        return loaded
    }

    fun str(id: Int): String {
        cache[id]?.let { return it }
        val resolved = testProvider?.invoke(id) ?: run {
            if (!ensureLoaded()) throw UnsatisfiedLinkError("gcsec native library unavailable")
            val bytes = b(id) ?: throw IllegalStateException("missing native vault entry")
            bytes.toString(Charsets.UTF_8)
        }
        cache[id] = resolved
        return resolved
    }

    fun verifyToken(context: Context): Int {
        if (testProvider != null) {
            lastNativeToken = MAGIC_OK
            return MAGIC_OK
        }
        if (!ensureLoaded()) return 0
        val token = v(context.applicationContext, BuildConfig.EXPECTED_CERT_SHA256.trim(), BuildConfig.DEBUG)
        lastNativeToken = token
        return token
    }

    fun isVerifiedOk(context: Context? = null): Boolean {
        if (testProvider != null) return true
        val token = if (context != null) verifyToken(context) else lastNativeToken
        return (token xor MAGIC_OK) == 0
    }

    @JvmStatic
    private external fun b(id: Int): ByteArray?

    @JvmStatic
    private external fun v(context: Context, expectedCert: String, isDebug: Boolean): Int
}
