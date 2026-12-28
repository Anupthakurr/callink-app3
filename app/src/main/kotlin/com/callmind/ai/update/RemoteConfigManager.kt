package com.callmind.ai.update

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.callmind.ai.BuildConfig
import com.callmind.ai.backend.AppSettings
import com.callmind.ai.security.AppSecurity
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight, BYOK-safe remote config & self-hosted APK updater.
 *
 * - Fetches a small anonymous static JSON file over HTTPS (zero user data or API keys sent).
 * - Supports kill switch (`enabled`), force-update gate (`minSupportedVersionCode`),
 *   optional announcement banner, remote Gemini model presets, and `salesEnabled` flag.
 * - Verifies downloaded APKs with constant-time SHA-256 AND Android PackageManager
 *   package name, versionCode (> current), and pinned active signing certificate SHA-256
 *   before launching the system installer.
 */
object RemoteConfigManager {
    const val UPDATE_DIR_NAME = "updates"
    const val APK_FILE_NAME = "gocall-update.apk"
    private const val PART_FILE_NAME = "gocall-update.apk.part"

    private const val PREFS_NAME = "gocall_remote_config"
    private const val KEY_CACHED_JSON = "cached_json"
    private const val KEY_FETCHED_AT_MS = "fetched_at_ms"
    private const val KEY_LAST_CHECK_MS = "last_check_ms"
    private const val KEY_OVERRIDE_URL = "override_url"
    private const val KEY_DISMISSED_ANNOUNCEMENT = "dismissed_announcement_id"

    private const val AUTO_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L
    private const val MAX_CONFIG_BYTES = 64 * 1024
    private const val MAX_APK_BYTES = 60L * 1024L * 1024L

    data class RemoteConfig(
        val enabled: Boolean = true,
        val disabledMessage: String = "",
        val minSupportedVersionCode: Int = 1,
        val latestVersionCode: Int = 0,
        val latestVersionName: String = "",
        val apkUrl: String = "",
        val apkSha256: String = "",
        val apkSizeBytes: Long = 0L,
        val releaseNotes: String = "",
        val announcement: String = "",
        val announcementId: String = "",
        val recommendedModel: String = "",
        val presetModels: List<String> = emptyList(),
        val salesEnabled: Boolean = true,
        val fetchedAtMs: Long = 0L,
    )

    data class Status(
        val isDisabled: Boolean,
        val forceUpdate: Boolean,
        val updateAvailable: Boolean,
        val hasValidUpdatePackage: Boolean,
    )

    data class CheckResult(
        val ok: Boolean,
        val config: RemoteConfig?,
        val error: String? = null,
    )

    data class DownloadResult(
        val ok: Boolean,
        val apkFile: File? = null,
        val error: String? = null,
    )

    data class ApkValidation(
        val valid: Boolean,
        val reason: String? = null,
    )

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "gocall-updater").apply { isDaemon = true }
    }
    private val checkInFlight = AtomicBoolean(false)
    private val downloadInFlight = AtomicBoolean(false)

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(false)
        .build()

    private val MODEL_NAME_REGEX = Regex("^[a-zA-Z0-9._-]{3,80}$")
    private val HEX_64_REGEX = Regex("^[0-9a-fA-F]{64}$")

    fun isUrlManagedByBuild(): Boolean = BuildConfig.REMOTE_CONFIG_URL.trim().isNotEmpty()

    fun configUrl(context: Context): String {
        val builtIn = BuildConfig.REMOTE_CONFIG_URL.trim()
        if (builtIn.isNotEmpty()) return builtIn
        return prefs(context).getString(KEY_OVERRIDE_URL, "").orEmpty().trim()
    }

    fun setOverrideUrl(context: Context, rawUrl: String): Boolean {
        if (isUrlManagedByBuild()) return false
        val clean = rawUrl.trim()
        if (clean.isNotEmpty() && !isValidHttpsUrl(clean)) return false
        prefs(context).edit()
            .putString(KEY_OVERRIDE_URL, clean)
            .remove(KEY_CACHED_JSON)
            .remove(KEY_FETCHED_AT_MS)
            .remove(KEY_LAST_CHECK_MS)
            .apply()
        return true
    }

    fun cached(context: Context): RemoteConfig? {
        val p = prefs(context)
        val raw = p.getString(KEY_CACHED_JSON, null) ?: return null
        val fetchedAt = p.getLong(KEY_FETCHED_AT_MS, 0L)
        return parseConfig(raw, fetchedAt)
    }

    fun lastCheckMs(context: Context): Long = prefs(context).getLong(KEY_LAST_CHECK_MS, 0L)

    fun isAnnouncementDismissed(context: Context, announcementId: String): Boolean {
        if (announcementId.isBlank()) return false
        return prefs(context).getString(KEY_DISMISSED_ANNOUNCEMENT, "") == announcementId
    }

    fun dismissAnnouncement(context: Context, announcementId: String) {
        if (announcementId.isBlank()) return
        prefs(context).edit().putString(KEY_DISMISSED_ANNOUNCEMENT, announcementId).apply()
    }

    fun status(context: Context): Status = evaluateStatus(cached(context), BuildConfig.VERSION_CODE)

    fun isSalesEnabled(context: Context): Boolean = cached(context)?.salesEnabled ?: true

    fun effectivePresetModels(context: Context): List<String> {
        val remote = cached(context) ?: return AppSettings.PRESET_MODELS
        val merged = buildList {
            if (remote.recommendedModel.isNotEmpty() && isSafeModelName(remote.recommendedModel)) {
                add(remote.recommendedModel)
            }
            remote.presetModels.forEach { if (isSafeModelName(it) && !contains(it)) add(it) }
        }
        return if (merged.isNotEmpty()) merged else AppSettings.PRESET_MODELS
    }

    fun shouldAutoCheck(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val url = configUrl(context)
        if (!isValidHttpsUrl(url)) return false
        val last = lastCheckMs(context)
        return last <= 0L || (nowMs - last) >= AUTO_CHECK_INTERVAL_MS
    }

    fun cleanupStaleApk(context: Context) {
        val dir = File(context.applicationContext.filesDir, UPDATE_DIR_NAME)
        val part = File(dir, PART_FILE_NAME)
        if (part.exists()) runCatching { part.delete() }
        val apk = File(dir, APK_FILE_NAME)
        if (!apk.exists()) return
        val archiveInfo = readArchiveInfo(context.applicationContext, apk)
        val versionCode = archiveVersionCode(archiveInfo)
        if (archiveInfo == null || archiveInfo.packageName != BuildConfig.APPLICATION_ID || versionCode <= BuildConfig.VERSION_CODE.toLong()) {
            runCatching { apk.delete() }
        }
    }

    fun checkForUpdates(context: Context, onComplete: (CheckResult) -> Unit) {
        val appCtx = context.applicationContext
        val url = configUrl(appCtx)
        if (url.isEmpty()) {
            onComplete(CheckResult(ok = false, config = cached(appCtx), error = "Update feed URL not configured"))
            return
        }
        if (!isValidHttpsUrl(url)) {
            onComplete(CheckResult(ok = false, config = cached(appCtx), error = "Update feed URL must use https://"))
            return
        }
        if (!checkInFlight.compareAndSet(false, true)) return
        worker.execute {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "GoCall.AI/${BuildConfig.VERSION_NAME}")
                    .header("Accept", "application/json")
                    .header("Cache-Control", "no-cache")
                    .get()
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        onComplete(CheckResult(false, cached(appCtx), "Server returned HTTP ${resp.code}"))
                        return@execute
                    }
                    if (!resp.request.url.isHttps) {
                        onComplete(CheckResult(false, cached(appCtx), "Refused non-HTTPS redirect"))
                        return@execute
                    }
                    val body = resp.body ?: run {
                        onComplete(CheckResult(false, cached(appCtx), "Empty response"))
                        return@execute
                    }
                    val bytes = readCapped(body.byteStream(), MAX_CONFIG_BYTES)
                        ?: run {
                            onComplete(CheckResult(false, cached(appCtx), "Config file too large"))
                            return@execute
                        }
                    val text = String(bytes, StandardCharsets.UTF_8)
                    val now = System.currentTimeMillis()
                    val parsed = parseConfig(text, now)
                        ?: run {
                            onComplete(CheckResult(false, cached(appCtx), "Invalid update manifest JSON"))
                            return@execute
                        }
                    prefs(appCtx).edit()
                        .putString(KEY_CACHED_JSON, text)
                        .putLong(KEY_FETCHED_AT_MS, now)
                        .putLong(KEY_LAST_CHECK_MS, now)
                        .apply()
                    cleanupStaleApk(appCtx)
                    onComplete(CheckResult(true, parsed, null))
                }
            } catch (t: Throwable) {
                val msg = t.message?.take(120)?.ifBlank { null } ?: t.javaClass.simpleName
                onComplete(CheckResult(false, cached(appCtx), msg))
            } finally {
                checkInFlight.set(false)
            }
        }
    }

    fun isDownloading(): Boolean = downloadInFlight.get()

    fun downloadAndVerifyApk(
        context: Context,
        config: RemoteConfig,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
        onComplete: (DownloadResult) -> Unit,
    ) {
        val appCtx = context.applicationContext
        if (!isValidHttpsUrl(config.apkUrl)) {
            onComplete(DownloadResult(false, error = "Update APK URL must use https://"))
            return
        }
        if (!HEX_64_REGEX.matches(config.apkSha256)) {
            onComplete(DownloadResult(false, error = "Update manifest is missing a valid SHA-256 checksum"))
            return
        }
        if (!downloadInFlight.compareAndSet(false, true)) {
            onComplete(DownloadResult(false, error = "Download already in progress"))
            return
        }
        worker.execute {
            val dir = File(appCtx.filesDir, UPDATE_DIR_NAME).apply { mkdirs() }
            val partFile = File(dir, PART_FILE_NAME)
            val finalFile = File(dir, APK_FILE_NAME)
            try {
                if (partFile.exists()) partFile.delete()
                val req = Request.Builder()
                    .url(config.apkUrl)
                    .header("User-Agent", "GoCall.AI/${BuildConfig.VERSION_NAME}")
                    .get()
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        onComplete(DownloadResult(false, error = "Download failed (HTTP ${resp.code})"))
                        return@execute
                    }
                    if (!resp.request.url.isHttps) {
                        onComplete(DownloadResult(false, error = "Refused non-HTTPS redirect"))
                        return@execute
                    }
                    val body = resp.body ?: run {
                        onComplete(DownloadResult(false, error = "Empty APK response"))
                        return@execute
                    }
                    val declaredTotal = body.contentLength().takeIf { it > 0L } ?: config.apkSizeBytes
                    if (declaredTotal > MAX_APK_BYTES) {
                        onComplete(DownloadResult(false, error = "APK exceeds maximum allowed size"))
                        return@execute
                    }
                    val digest = MessageDigest.getInstance("SHA-256")
                    val buf = ByteArray(16 * 1024)
                    var totalRead = 0L
                    var lastReportMs = 0L
                    body.byteStream().use { input ->
                        FileOutputStream(partFile).use { out ->
                            while (true) {
                                val n = input.read(buf)
                                if (n == -1) break
                                totalRead += n
                                if (totalRead > MAX_APK_BYTES) {
                                    throw IllegalStateException("APK exceeds maximum allowed size")
                                }
                                digest.update(buf, 0, n)
                                out.write(buf, 0, n)
                                val now = System.currentTimeMillis()
                                if (now - lastReportMs >= 120L) {
                                    lastReportMs = now
                                    onProgress(totalRead, declaredTotal)
                                }
                            }
                            out.fd.sync()
                        }
                    }
                    onProgress(totalRead, declaredTotal)

                    val gotSha = bytesToUpperHex(digest.digest())
                    if (!matchesSha256(gotSha, config.apkSha256)) {
                        partFile.delete()
                        onComplete(DownloadResult(false, error = "SHA-256 checksum mismatch — download deleted"))
                        return@execute
                    }

                    val expectedCert = BuildConfig.EXPECTED_CERT_SHA256.trim().uppercase(Locale.US)
                        .ifEmpty { AppSecurity.currentSigningCertSha256(appCtx)?.uppercase(Locale.US).orEmpty() }
                    val archiveInfo = readArchiveInfo(appCtx, partFile)
                    val archiveCert = archiveCertSha256(archiveInfo)
                    val validation = validateApkArchiveInfo(
                        packageName = archiveInfo?.packageName,
                        versionCode = archiveVersionCode(archiveInfo),
                        certSha256 = archiveCert,
                        expectedPackage = BuildConfig.APPLICATION_ID,
                        currentVersionCode = BuildConfig.VERSION_CODE,
                        expectedCertSha256 = expectedCert,
                    )
                    if (!validation.valid) {
                        partFile.delete()
                        onComplete(DownloadResult(false, error = validation.reason ?: "Update verification failed"))
                        return@execute
                    }

                    if (finalFile.exists()) finalFile.delete()
                    if (!partFile.renameTo(finalFile)) {
                        partFile.copyTo(finalFile, overwrite = true)
                        partFile.delete()
                    }
                    onComplete(DownloadResult(true, apkFile = finalFile))
                }
            } catch (t: Throwable) {
                runCatching { partFile.delete() }
                val msg = t.message?.take(120)?.ifBlank { null } ?: t.javaClass.simpleName
                onComplete(DownloadResult(false, error = msg))
            } finally {
                downloadInFlight.set(false)
            }
        }
    }

    /** Returns true if Android's installer UI launched, false if user must allow "Install unknown apps" first. */
    fun canRequestPackageInstalls(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else true

    fun openInstallPermissionSettings(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${activity.packageName}"),
            )
            runCatching { activity.startActivity(intent) }
        }
    }

    fun launchInstaller(activity: Activity, apkFile: File): Boolean {
        if (!apkFile.isFile) return false
        if (!canRequestPackageInstalls(activity)) return false
        val uri = UpdateApkProvider.contentUri(activity.packageName)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, UpdateApkProvider.APK_MIME)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            activity.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun cachedVerifiedApk(context: Context, expectedConfig: RemoteConfig? = null): File? {
        val appCtx = context.applicationContext
        val f = File(File(appCtx.filesDir, UPDATE_DIR_NAME), APK_FILE_NAME)
        if (!f.isFile) return null
        if (expectedConfig != null) {
            if (!HEX_64_REGEX.matches(expectedConfig.apkSha256)) return null
            val info = readArchiveInfo(appCtx, f) ?: return null
            if (info.packageName != BuildConfig.APPLICATION_ID) return null
            if (archiveVersionCode(info) != expectedConfig.latestVersionCode.toLong()) return null
            val gotSha = runCatching {
                val md = MessageDigest.getInstance("SHA-256")
                f.inputStream().use { ins ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n == -1) break
                        md.update(buf, 0, n)
                    }
                }
                bytesToUpperHex(md.digest())
            }.getOrNull() ?: return null
            if (!matchesSha256(gotSha, expectedConfig.apkSha256)) {
                runCatching { f.delete() }
                return null
            }
        }
        return f
    }

    // ---- Pure testable helpers ----

    internal fun parseConfig(rawJson: String, fetchedAtMs: Long = 0L): RemoteConfig? {
        if (rawJson.length > MAX_CONFIG_BYTES) return null
        return runCatching {
            val obj = JSONObject(rawJson)
            val modelsArr = obj.optJSONArray("presetModels")
            val models = buildList {
                if (modelsArr != null) {
                    val count = minOf(modelsArr.length(), 12)
                    for (i in 0 until count) {
                        val m = modelsArr.optString(i, "").trim()
                        if (isSafeModelName(m) && !contains(m)) add(m)
                    }
                }
            }
            val recommended = obj.optString("recommendedModel", "").trim().takeIf(::isSafeModelName).orEmpty()
            val rawSha = obj.optString("apkSha256", "").trim().uppercase(Locale.US)
            RemoteConfig(
                enabled = obj.optBoolean("enabled", true),
                disabledMessage = obj.optString("disabledMessage", "").trim().take(400),
                minSupportedVersionCode = obj.optInt("minSupportedVersionCode", 1).coerceAtLeast(0),
                latestVersionCode = obj.optInt("latestVersionCode", 0).coerceAtLeast(0),
                latestVersionName = obj.optString("latestVersionName", "").trim().take(40),
                apkUrl = obj.optString("apkUrl", "").trim().take(500),
                apkSha256 = rawSha.takeIf { HEX_64_REGEX.matches(it) }.orEmpty(),
                apkSizeBytes = obj.optLong("apkSizeBytes", 0L).coerceIn(0L, MAX_APK_BYTES),
                releaseNotes = obj.optString("releaseNotes", "").trim().take(800),
                announcement = obj.optString("announcement", "").trim().take(280),
                announcementId = obj.optString("announcementId", "").trim().take(64),
                recommendedModel = recommended,
                presetModels = models,
                salesEnabled = obj.optBoolean("salesEnabled", true),
                fetchedAtMs = fetchedAtMs,
            )
        }.getOrNull()
    }

    internal fun evaluateStatus(config: RemoteConfig?, currentVersionCode: Int): Status {
        if (config == null) {
            return Status(
                isDisabled = false,
                forceUpdate = false,
                updateAvailable = false,
                hasValidUpdatePackage = false,
            )
        }
        val hasValidPkg = isValidHttpsUrl(config.apkUrl) && HEX_64_REGEX.matches(config.apkSha256)
        val updateAvail = config.latestVersionCode > currentVersionCode && hasValidPkg
        val force = config.minSupportedVersionCode > currentVersionCode
        return Status(
            isDisabled = !config.enabled,
            forceUpdate = force,
            updateAvailable = updateAvail,
            hasValidUpdatePackage = hasValidPkg,
        )
    }

    internal fun isValidHttpsUrl(raw: String): Boolean {
        if (raw.isBlank() || raw.length > 500) return false
        return runCatching {
            val uri = URI(raw.trim())
            uri.scheme?.equals("https", ignoreCase = true) == true &&
                !uri.host.isNullOrBlank() &&
                uri.userInfo == null
        }.getOrDefault(false)
    }

    internal fun isSafeModelName(raw: String): Boolean = MODEL_NAME_REGEX.matches(raw.trim())

    internal fun matchesSha256(gotHex: String, expectedHex: String): Boolean {
        val g = gotHex.trim().uppercase(Locale.US)
        val e = expectedHex.trim().uppercase(Locale.US)
        if (!HEX_64_REGEX.matches(g) || !HEX_64_REGEX.matches(e)) return false
        return MessageDigest.isEqual(
            g.toByteArray(StandardCharsets.US_ASCII),
            e.toByteArray(StandardCharsets.US_ASCII),
        )
    }

    internal fun validateApkArchiveInfo(
        packageName: String?,
        versionCode: Long,
        certSha256: String?,
        expectedPackage: String,
        currentVersionCode: Int,
        expectedCertSha256: String,
    ): ApkValidation {
        if (packageName != expectedPackage) {
            return ApkValidation(false, "Downloaded APK package name mismatch")
        }
        if (versionCode <= currentVersionCode.toLong()) {
            return ApkValidation(false, "Downloaded APK is not newer than installed version")
        }
        if (expectedCertSha256.isBlank()) {
            return ApkValidation(false, "Missing pinned signing certificate")
        }
        if (!matchesSha256(certSha256.orEmpty(), expectedCertSha256)) {
            return ApkValidation(false, "Downloaded APK signature does not match GoCall.AI")
        }
        return ApkValidation(true, null)
    }

    private fun readCapped(input: java.io.InputStream, maxBytes: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n == -1) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun readArchiveInfo(context: Context, apkFile: File) = runCatching {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, flags)
    }.getOrNull()

    private fun archiveVersionCode(info: android.content.pm.PackageInfo?): Long {
        if (info == null) return 0L
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }

    private fun archiveCertSha256(info: android.content.pm.PackageInfo?): String? {
        if (info == null) return null
        val sigBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val si = info.signingInfo ?: return null
            val signers = si.apkContentsSigners?.takeIf { it.isNotEmpty() }
                ?: si.signingCertificateHistory?.let { arrayOf(it.last()) }
            signers?.firstOrNull()?.toByteArray()
        } else {
            @Suppress("DEPRECATION")
            info.signatures?.firstOrNull()?.toByteArray()
        } ?: return null
        return AppSecurity.sha256Hex(sigBytes)
    }

    private fun bytesToUpperHex(bytes: ByteArray): String {
        val hex = "0123456789ABCDEF"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
