package com.callmind.ai.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed Android Keystore AES-256-GCM encryption for API keys, tokens, and local keys.
 *
 * Format:
 * - `enc:v2:<iv_b64>:<ciphertext_b64>` (AES-256-GCM with optional AAD bound to the storage slot)
 * - `enc:v1:<iv_b64>:<ciphertext_b64>` (legacy no-AAD format, decrypted for seamless migration)
 *
 * Encryption fails closed: if Android Keystore fails, an exception is thrown rather than
 * silently storing plaintext.
 */
object KeystoreCrypto {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "gocall_master_key_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val PREFIX_V1 = "enc:v1:"
    private const val PREFIX_V2 = "enc:v2:"
    private const val GCM_TAG_BITS = 128

    fun isEncrypted(value: String): Boolean = value.startsWith(PREFIX_V2)

    fun encrypt(plaintext: String, aad: String? = null): String {
        if (plaintext.isEmpty()) return ""
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        if (!aad.isNullOrEmpty()) {
            cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        }
        val iv = Base64.getEncoder().withoutPadding().encodeToString(cipher.iv)
        val ct = Base64.getEncoder().withoutPadding().encodeToString(
            cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8)),
        )
        return "$PREFIX_V2$iv:$ct"
    }

    fun decrypt(stored: String, aad: String? = null): String {
        if (stored.isEmpty()) return ""
        val (payload, useAad) = when {
            stored.startsWith(PREFIX_V2) -> stored.removePrefix(PREFIX_V2) to true
            stored.startsWith(PREFIX_V1) -> stored.removePrefix(PREFIX_V1) to false
            else -> return stored // seamless migration from legacy plaintext
        }
        val sep = payload.indexOf(':')
        if (sep <= 0) return ""
        return runCatching {
            val iv = Base64.getDecoder().decode(payload.substring(0, sep))
            val ct = Base64.getDecoder().decode(payload.substring(sep + 1))
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            if (useAad && !aad.isNullOrEmpty()) {
                cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
            }
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrDefault("")
    }

    fun isEncryptedBytes(bytes: ByteArray): Boolean =
        bytes.size > PREFIX_V2.length &&
            String(bytes, 0, PREFIX_V2.length, Charsets.US_ASCII) == PREFIX_V2

    fun encryptBytes(plaintext: ByteArray, aad: String? = null): ByteArray {
        val b64 = Base64.getEncoder().withoutPadding().encodeToString(plaintext)
        return encrypt(b64, aad).toByteArray(Charsets.US_ASCII)
    }

    fun decryptBytes(stored: ByteArray, aad: String? = null): ByteArray {
        if (!isEncryptedBytes(stored)) return stored // legacy raw bytes migration
        val text = String(stored, Charsets.US_ASCII)
        val b64 = decrypt(text, aad)
        if (b64.isEmpty()) throw SecurityException("Failed to decrypt stored binary secret")
        return Base64.getDecoder().decode(b64)
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }
}
