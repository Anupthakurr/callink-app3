package com.callmind.ai.security

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Debug
import com.callmind.ai.BuildConfig
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/**
 * Defense-in-depth runtime integrity, anti-tamper, anti-debug, and instrumentation checks.
 *
 * Note: No client-side check can guarantee 100% immunity against a determined attacker with
 * root/physical access, so these checks are paired with R8 obfuscation, Android Keystore
 * AES-256-GCM encryption, scoped TLS network policy, and disabled backups to sharply raise
 * reverse-engineering and repackaging cost.
 */
object AppSecurity {
    data class IntegrityReport(
        val tampered: Boolean,
        val reasons: List<String>,
        val certSha256: String? = null,
    )

    @Volatile
    var lastReport: IntegrityReport = IntegrityReport(false, emptyList())
        private set

    fun check(context: Context): IntegrityReport {
        val appCtx = context.applicationContext
        val certSha = currentSigningCertSha256(appCtx)
        val tracerPid = readTracerPid()
        val hooked = hasInstrumentationInMaps()
        val debugFlag = (appCtx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val debugger = Debug.isDebuggerConnected() || Debug.waitingForDebugger()
        val expectedCert = BuildConfig.EXPECTED_CERT_SHA256.trim().uppercase(Locale.US)

        val nativeOk = NativeVault.isVerifiedOk(appCtx)
        val report = evaluateIntegrity(
            isReleaseBuild = !BuildConfig.DEBUG,
            packageName = appCtx.packageName,
            expectedPackageName = BuildConfig.APPLICATION_ID,
            certSha256 = certSha,
            expectedCertSha256 = expectedCert,
            hasDebuggableFlag = debugFlag,
            debuggerAttached = debugger,
            tracerPid = tracerPid,
            instrumentationDetected = hooked || (!BuildConfig.DEBUG && !nativeOk),
        )
        lastReport = report
        return report
    }

    internal fun evaluateIntegrity(
        isReleaseBuild: Boolean,
        packageName: String,
        expectedPackageName: String,
        certSha256: String?,
        expectedCertSha256: String,
        hasDebuggableFlag: Boolean,
        debuggerAttached: Boolean,
        tracerPid: Int,
        instrumentationDetected: Boolean,
    ): IntegrityReport {
        val reasons = mutableListOf<String>()
        if (packageName != expectedPackageName) {
            reasons += "package_mismatch"
        }
        if (expectedCertSha256.isNotEmpty() && certSha256?.uppercase(Locale.US) != expectedCertSha256.uppercase(Locale.US)) {
            reasons += "signature_mismatch"
        }
        if (isReleaseBuild) {
            if (hasDebuggableFlag) reasons += "debuggable_manifest"
            if (debuggerAttached) reasons += "debugger_attached"
            if (tracerPid > 0) reasons += "tracer_attached"
            if (instrumentationDetected) reasons += "instrumentation_hook"
        }
        return IntegrityReport(tampered = reasons.isNotEmpty(), reasons = reasons, certSha256 = certSha256)
    }

    fun currentSigningCertSha256(context: Context): String? = runCatching {
        val pm = context.packageManager
        val sigBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            val signingInfo = info.signingInfo ?: return null
            val signers = if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                // On v3 key rotation, apkContentsSigners holds the active signer for this APK
                // (whereas signingCertificateHistory[0] is the oldest retired cert).
                signingInfo.apkContentsSigners?.takeIf { it.isNotEmpty() }
                    ?: signingInfo.signingCertificateHistory?.let { arrayOf(it.last()) }
            }
            signers?.firstOrNull()?.toByteArray()
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
                .signatures?.firstOrNull()?.toByteArray()
        } ?: return null
        sha256Hex(sigBytes)
    }.getOrNull()

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xFF
                append(HEX[v ushr 4])
                append(HEX[v and 0x0F])
            }
        }
    }

    internal fun parseTracerPid(procStatusText: String): Int {
        for (line in procStatusText.lineSequence()) {
            if (line.startsWith("TracerPid:")) {
                return line.substringAfter(':').trim().toIntOrNull() ?: 0
            }
        }
        return 0
    }

    internal fun containsInstrumentationMarker(mapsText: String): Boolean {
        val lower = mapsText.lowercase(Locale.US)
        val markers = arrayOf(
            revealBytes(byteArrayOf(0x3C, 0x28, 0x33, 0x3E, 0x3B, 0x77, 0x3B, 0x3D, 0x3F, 0x34, 0x2E), 0x5A), // frida-agent
            revealBytes(byteArrayOf(0x3C, 0x28, 0x33, 0x3E, 0x3B, 0x77, 0x3D, 0x3B, 0x3E, 0x3D, 0x3F, 0x2E), 0x5A), // frida-gadget
            revealBytes(byteArrayOf(0x22, 0x2A, 0x35, 0x29, 0x3F, 0x3E, 0x38, 0x28, 0x33, 0x3E, 0x3D, 0x3F), 0x5A), // xposedbridge
            revealBytes(byteArrayOf(0x36, 0x33, 0x38, 0x29, 0x2F, 0x38, 0x29, 0x2E, 0x28, 0x3B, 0x2E, 0x3F), 0x5A), // libsubstrate
        )
        return markers.any { lower.contains(it) }
    }

    /** Tiny XOR helper to keep sensitive marker literals out of plain DEX string tables. */
    internal fun revealBytes(encoded: ByteArray, key: Int): String =
        String(ByteArray(encoded.size) { i -> (encoded[i].toInt() xor key).toByte() }, Charsets.UTF_8)

    private fun readTracerPid(): Int = runCatching {
        parseTracerPid(File("/proc/self/status").readText())
    }.getOrDefault(0)

    private fun hasInstrumentationInMaps(): Boolean = runCatching {
        containsInstrumentationMarker(File("/proc/self/maps").readText())
    }.getOrDefault(false)

    private val HEX = charArrayOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'A', 'B', 'C', 'D', 'E', 'F')
}
