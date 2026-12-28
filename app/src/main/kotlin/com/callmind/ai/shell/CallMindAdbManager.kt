package com.callmind.ai.shell

import android.content.Context
import android.os.Build
import com.callmind.ai.security.KeystoreCrypto
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.TimeUnit

/**
 * ADB client identity for this app; the phone remembers this key after one-time wireless pairing.
 * Private key bytes are encrypted at rest with Android Keystore AES-256-GCM (mode 0600).
 */
class CallMindAdbManager private constructor(context: Context) : AbsAdbConnectionManager() {
    private val dir = File(context.filesDir, "adb").apply { mkdirs() }
    private val keyFile = File(dir, "adbkey.pk8")
    private val certFile = File(dir, "adbkey.crt")
    private val privateKey: PrivateKey
    private val certificate: Certificate

    init {
        api = Build.VERSION.SDK_INT
        if (!keyFile.exists() || !certFile.exists()) generate()
        val rawKey = keyFile.readBytes()
        val pkcs8 = if (KeystoreCrypto.isEncryptedBytes(rawKey)) {
            KeystoreCrypto.decryptBytes(rawKey, aad = KEY_AAD)
        } else {
            // Seamless one-time migration from legacy plaintext PKCS#8 key file.
            writeEncryptedPrivateKey(rawKey)
            rawKey
        }
        privateKey = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
        certificate = certFile.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
    }

    override fun getPrivateKey(): PrivateKey = privateKey

    override fun getCertificate(): Certificate = certificate

    override fun getDeviceName(): String = "callmind-ai"

    private fun generate() {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val name = X500Name("CN=callmind-ai")
        val now = System.currentTimeMillis()
        val holder = JcaX509v3CertificateBuilder(
            name,
            BigInteger.valueOf(now),
            Date(now - TimeUnit.DAYS.toMillis(1)),
            Date(now + TimeUnit.DAYS.toMillis(365L * 30)),
            name,
            pair.public,
        ).build(JcaContentSignerBuilder("SHA256withRSA").build(pair.private))
        val cert = JcaX509CertificateConverter().getCertificate(holder)
        writeEncryptedPrivateKey(pair.private.encoded)
        certFile.writeBytes(cert.encoded)
        restrictOwnerOnly(certFile)
    }

    private fun writeEncryptedPrivateKey(pkcs8Bytes: ByteArray) {
        val encrypted = KeystoreCrypto.encryptBytes(pkcs8Bytes, aad = KEY_AAD)
        val tmp = File(dir, "${keyFile.name}.tmp")
        tmp.writeBytes(encrypted)
        restrictOwnerOnly(tmp)
        if (!tmp.renameTo(keyFile)) {
            keyFile.writeBytes(encrypted)
            tmp.delete()
        }
        restrictOwnerOnly(keyFile)
    }

    private fun restrictOwnerOnly(file: File) {
        runCatching {
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setExecutable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
        }
    }

    companion object {
        private const val KEY_AAD = "adb_private_key_v1"

        @Volatile
        private var instance: CallMindAdbManager? = null

        fun get(context: Context): CallMindAdbManager =
            instance ?: synchronized(this) {
                instance ?: CallMindAdbManager(context.applicationContext).also { instance = it }
            }
    }
}
