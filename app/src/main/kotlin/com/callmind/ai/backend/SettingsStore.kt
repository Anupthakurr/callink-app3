package com.callmind.ai.backend

import android.content.Context
import com.callmind.ai.security.KeystoreCrypto
import java.security.SecureRandom
import java.util.Base64

/** Local private storage for AI, call assistant, and embedded backend server settings.
 *  Sensitive keys/tokens are encrypted at rest with Android Keystore AES-256-GCM.
 */
class SettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("callmind_settings", Context.MODE_PRIVATE)

    @Synchronized
    fun load(): AppSettings {
        val rawInternal = prefs.getString(KEY_INTERNAL_TOKEN, "").orEmpty()
        var internalToken = KeystoreCrypto.decrypt(rawInternal, aad = KEY_INTERNAL_TOKEN)
        if (internalToken.isBlank()) {
            internalToken = randomToken(32)
            prefs.edit().putString(KEY_INTERNAL_TOKEN, KeystoreCrypto.encrypt(internalToken, aad = KEY_INTERNAL_TOKEN)).apply()
        } else if (!KeystoreCrypto.isEncrypted(rawInternal)) {
            prefs.edit().putString(KEY_INTERNAL_TOKEN, KeystoreCrypto.encrypt(internalToken, aad = KEY_INTERNAL_TOKEN)).apply()
        }

        val rawGemini = prefs.getString(KEY_GEMINI_API_KEY, "").orEmpty()
        val geminiKey = KeystoreCrypto.decrypt(rawGemini, aad = KEY_GEMINI_API_KEY)
        if (geminiKey.isNotEmpty() && !KeystoreCrypto.isEncrypted(rawGemini)) {
            prefs.edit().putString(KEY_GEMINI_API_KEY, KeystoreCrypto.encrypt(geminiKey, aad = KEY_GEMINI_API_KEY)).apply()
        }

        return AppSettings(
            geminiApiKey = geminiKey,
            geminiModel = prefs.getString(KEY_GEMINI_MODEL, AppSettings.DEFAULT_MODEL)
                ?.takeIf { it.isNotBlank() } ?: AppSettings.DEFAULT_MODEL,
            voice = prefs.getString(KEY_VOICE, AppSettings.DEFAULT_VOICE)
                ?.takeIf { it.isNotBlank() } ?: AppSettings.DEFAULT_VOICE,
            defaultLanguage = AppSettings.languageByCode(prefs.getString(KEY_DEFAULT_LANGUAGE, AppSettings.DEFAULT_LANGUAGE)).code,
            ownerName = prefs.getString(KEY_OWNER_NAME, "Me")
                ?.takeIf { it.isNotBlank() } ?: "Me",
            ownerAbout = prefs.getString(KEY_OWNER_ABOUT, "").orEmpty(),
            autoAnswer = prefs.getBoolean(KEY_AUTO_ANSWER, false),
            autoAnswerDelaySec = prefs.getInt(KEY_AUTO_ANSWER_DELAY, 1).coerceIn(0, 15),
            outboundIntro = prefs.getString(KEY_OUTBOUND_INTRO, "").orEmpty(),
            maxCallMinutes = prefs.getInt(KEY_MAX_CALL_MIN, 5).coerceIn(1, 30),
            preferredPhoneAccountId = prefs.getString(KEY_PREFERRED_PHONE_ACCOUNT, "").orEmpty(),
            callRecordingEnabled = prefs.getBoolean(KEY_CALL_RECORDING_ENABLED, false),
            internalToken = internalToken,
        )
    }

    @Synchronized
    fun save(settings: AppSettings) {
        prefs.edit()
            .putString(KEY_GEMINI_API_KEY, KeystoreCrypto.encrypt(settings.geminiApiKey.trim(), aad = KEY_GEMINI_API_KEY))
            .putString(KEY_GEMINI_MODEL, settings.geminiModel.trim().ifBlank { AppSettings.DEFAULT_MODEL })
            .putString(KEY_VOICE, settings.voice.trim().ifBlank { AppSettings.DEFAULT_VOICE })
            .putString(KEY_DEFAULT_LANGUAGE, AppSettings.languageByCode(settings.defaultLanguage).code)
            .putString(KEY_OWNER_NAME, settings.ownerName.trim().ifBlank { "Me" })
            .putString(KEY_OWNER_ABOUT, settings.ownerAbout.trim())
            .putBoolean(KEY_AUTO_ANSWER, settings.autoAnswer)
            .putInt(KEY_AUTO_ANSWER_DELAY, settings.autoAnswerDelaySec.coerceIn(0, 15))
            .putString(KEY_OUTBOUND_INTRO, settings.outboundIntro.trim())
            .putInt(KEY_MAX_CALL_MIN, settings.maxCallMinutes.coerceIn(1, 30))
            .putString(KEY_PREFERRED_PHONE_ACCOUNT, settings.preferredPhoneAccountId.trim())
            .putBoolean(KEY_CALL_RECORDING_ENABLED, settings.callRecordingEnabled)
            .commit()
    }

    @Synchronized
    fun setDefaultLanguage(languageCode: String) {
        prefs.edit().putString(KEY_DEFAULT_LANGUAGE, AppSettings.languageByCode(languageCode).code).commit()
    }

    @Synchronized
    fun setCallRecordingEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_CALL_RECORDING_ENABLED, enabled).commit()
    }

    @Synchronized
    fun setPreferredPhoneAccountId(accountId: String) {
        prefs.edit().putString(KEY_PREFERRED_PHONE_ACCOUNT, accountId.trim()).commit()
    }

    @Synchronized
    fun setAutoAnswer(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_ANSWER, enabled).commit()
    }

    private fun randomToken(bytes: Int): String =
        ByteArray(bytes).also(SecureRandom()::nextBytes)
            .let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    private companion object {
        const val KEY_GEMINI_API_KEY = "gemini_api_key"
        const val KEY_GEMINI_MODEL = "gemini_model"
        const val KEY_VOICE = "voice"
        const val KEY_DEFAULT_LANGUAGE = "default_language"
        const val KEY_OWNER_NAME = "owner_name"
        const val KEY_OWNER_ABOUT = "owner_about"
        const val KEY_AUTO_ANSWER = "auto_answer"
        const val KEY_AUTO_ANSWER_DELAY = "auto_answer_delay_sec"
        const val KEY_OUTBOUND_INTRO = "outbound_intro"
        const val KEY_MAX_CALL_MIN = "max_call_minutes"
        const val KEY_PREFERRED_PHONE_ACCOUNT = "preferred_phone_account_id"
        const val KEY_CALL_RECORDING_ENABLED = "call_recording_enabled"
        const val KEY_INTERNAL_TOKEN = "internal_token"
    }
}
