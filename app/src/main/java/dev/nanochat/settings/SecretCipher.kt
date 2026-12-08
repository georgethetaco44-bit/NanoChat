package dev.nanochat.settings

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface KeyCipher {
    fun encrypt(plain: String): String
    fun decrypt(stored: String): String
}

internal class AesGcmKeyCipher(
    private val keyProvider: () -> SecretKey,
) : KeyCipher {

    override fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keyProvider())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val combined = byteArrayOf(iv.size.toByte()) + iv + ciphertext
        return PREFIX + Base64.getEncoder().encodeToString(combined)
    }

    override fun decrypt(stored: String): String {
        if (stored.isEmpty()) return ""
        if (!stored.startsWith(PREFIX)) return stored
        return try {
            val bytes = Base64.getDecoder().decode(stored.removePrefix(PREFIX))
            if (bytes.size <= 1) return ""
            val ivLen = bytes[0].toInt() and 0xFF
            if (ivLen !in 12..16 || bytes.size <= 1 + ivLen + TAG_BYTES) return ""
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val spec = GCMParameterSpec(TAG_BITS, bytes, 1, ivLen)
            cipher.init(Cipher.DECRYPT_MODE, keyProvider(), spec)
            val plainBytes = cipher.doFinal(bytes, 1 + ivLen, bytes.size - 1 - ivLen)
            String(plainBytes, Charsets.UTF_8)
        } catch (_: GeneralSecurityException) {
            ""
        } catch (_: IllegalArgumentException) {
            ""
        }
    }

    internal companion object {
        const val PREFIX = "enc:v1:"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128
        private const val TAG_BYTES = TAG_BITS / 8
    }
}

class AndroidKeystoreCipher(
    private val alias: String = "nanochat_brave_api_key",
) : KeyCipher {
    private val delegate = AesGcmKeyCipher(::getOrCreateKey)

    override fun encrypt(plain: String): String = delegate.encrypt(plain)

    override fun decrypt(stored: String): String = delegate.decrypt(stored)

    @Synchronized
    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = (ks.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey
        if (existing != null) return existing

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    private companion object {
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    }
}
