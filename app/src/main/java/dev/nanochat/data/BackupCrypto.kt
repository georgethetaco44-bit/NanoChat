package dev.nanochat.data

import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class BackupCryptoException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Passphrase-based AES-256-GCM encryption for exported NanoChat backup archives.
 *
 * Wire format: 9-byte ASCII magic (`NCHATBKP1`) + 16-byte random salt + 12-byte random IV +
 * AES-256-GCM ciphertext with 128-bit authentication tag.
 */
object BackupCrypto {
    private val MAGIC = "NCHATBKP1".toByteArray(Charsets.US_ASCII)
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val HEADER_BYTES = 9 + SALT_BYTES + IV_BYTES
    private const val TAG_BITS = 128
    private const val TAG_BYTES = TAG_BITS / 8
    private const val PBKDF2_ITERATIONS = 120_000
    private const val KEY_BITS = 256
    private const val KDF_ALGORITHM = "PBKDF2WithHmacSHA256"
    private const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"

    private val random = SecureRandom()

    fun isEncrypted(bytes: ByteArray): Boolean {
        if (bytes.size < MAGIC.size) return false
        for (i in MAGIC.indices) {
            if (bytes[i] != MAGIC[i]) return false
        }
        return true
    }

    fun encrypt(plainZip: ByteArray, passphrase: String): ByteArray {
        if (passphrase.isBlank()) {
            throw BackupCryptoException("Passphrase must not be blank.")
        }
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val ciphertext = try {
            val key = deriveKey(passphrase, salt)
            val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            cipher.doFinal(plainZip)
        } catch (e: GeneralSecurityException) {
            throw BackupCryptoException("Failed to encrypt backup.", e)
        }
        val out = ByteArray(HEADER_BYTES + ciphertext.size)
        System.arraycopy(MAGIC, 0, out, 0, MAGIC.size)
        System.arraycopy(salt, 0, out, MAGIC.size, SALT_BYTES)
        System.arraycopy(iv, 0, out, MAGIC.size + SALT_BYTES, IV_BYTES)
        System.arraycopy(ciphertext, 0, out, HEADER_BYTES, ciphertext.size)
        return out
    }

    fun decrypt(payload: ByteArray, passphrase: String): ByteArray {
        if (passphrase.isBlank()) {
            throw BackupCryptoException("Passphrase must not be blank.")
        }
        if (!isEncrypted(payload)) {
            throw BackupCryptoException("Not an encrypted NanoChat backup file.")
        }
        if (payload.size < HEADER_BYTES + TAG_BYTES) {
            throw BackupCryptoException("Wrong passphrase or corrupted backup file.")
        }
        val salt = payload.copyOfRange(MAGIC.size, MAGIC.size + SALT_BYTES)
        val iv = payload.copyOfRange(MAGIC.size + SALT_BYTES, HEADER_BYTES)
        return try {
            val key = deriveKey(passphrase, salt)
            val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            cipher.doFinal(payload, HEADER_BYTES, payload.size - HEADER_BYTES)
        } catch (e: AEADBadTagException) {
            throw BackupCryptoException("Wrong passphrase or corrupted backup file.", e)
        } catch (e: GeneralSecurityException) {
            throw BackupCryptoException("Wrong passphrase or corrupted backup file.", e)
        }
    }

    private fun deriveKey(passphrase: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_BITS)
        val encoded = try {
            SecretKeyFactory.getInstance(KDF_ALGORITHM).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        return try {
            SecretKeySpec(encoded, "AES")
        } finally {
            encoded.fill(0)
        }
    }
}
