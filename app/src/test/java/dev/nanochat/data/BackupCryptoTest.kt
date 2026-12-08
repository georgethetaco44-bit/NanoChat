package dev.nanochat.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupCryptoTest {

    @Test
    fun encryptAndDecryptRoundTripPreservesPayload() {
        val plain = "PK\u0003\u0004synthetic-zip-payload-with-unicode-\u2603".toByteArray(Charsets.UTF_8)
        val encrypted = BackupCrypto.encrypt(plain, "correct horse battery staple")

        assertTrue(BackupCrypto.isEncrypted(encrypted))
        assertTrue(encrypted.size > plain.size + 37)
        val decrypted = BackupCrypto.decrypt(encrypted, "correct horse battery staple")
        assertArrayEquals(plain, decrypted)
    }

    @Test
    fun encryptProducesDistinctSaltAndIvOnRepeatedCalls() {
        val plain = ByteArray(128) { it.toByte() }
        val first = BackupCrypto.encrypt(plain, "passphrase")
        val second = BackupCrypto.encrypt(plain, "passphrase")

        assertFalse(first.contentEquals(second))
        assertArrayEquals(plain, BackupCrypto.decrypt(first, "passphrase"))
        assertArrayEquals(plain, BackupCrypto.decrypt(second, "passphrase"))
    }

    @Test
    fun encryptAndDecryptEmptyPayloadRoundTrips() {
        val empty = ByteArray(0)
        val encrypted = BackupCrypto.encrypt(empty, "secret")
        assertTrue(BackupCrypto.isEncrypted(encrypted))
        assertArrayEquals(empty, BackupCrypto.decrypt(encrypted, "secret"))
    }

    @Test
    fun wrongPassphraseThrowsBackupCryptoException() {
        val encrypted = BackupCrypto.encrypt("hello backup".toByteArray(), "right-passphrase")

        val ex = assertThrows(BackupCryptoException::class.java) {
            BackupCrypto.decrypt(encrypted, "wrong-passphrase")
        }
        assertEquals("Wrong passphrase or corrupted backup file.", ex.message)
    }

    @Test
    fun blankPassphraseIsRejectedOnEncryptAndDecrypt() {
        assertThrows(BackupCryptoException::class.java) {
            BackupCrypto.encrypt("data".toByteArray(), "   ")
        }
        val encrypted = BackupCrypto.encrypt("data".toByteArray(), "valid")
        assertThrows(BackupCryptoException::class.java) {
            BackupCrypto.decrypt(encrypted, "")
        }
    }

    @Test
    fun truncatedAndCorruptedPayloadsAreRejected() {
        val encrypted = BackupCrypto.encrypt("sensitive payload bytes".toByteArray(), "pw")

        // Truncated right after magic header
        val onlyMagic = encrypted.copyOf(9)
        assertTrue(BackupCrypto.isEncrypted(onlyMagic))
        assertThrows(BackupCryptoException::class.java) {
            BackupCrypto.decrypt(onlyMagic, "pw")
        }

        // Truncated inside GCM tag (header is 9 + 16 + 12 = 37, tag is 16)
        val shortTag = encrypted.copyOf(37 + 10)
        assertThrows(BackupCryptoException::class.java) {
            BackupCrypto.decrypt(shortTag, "pw")
        }

        // Flipped bit in ciphertext / auth tag
        val flippedCipher = encrypted.copyOf()
        flippedCipher[flippedCipher.lastIndex] = (flippedCipher[flippedCipher.lastIndex].toInt() xor 0x01).toByte()
        assertThrows(BackupCryptoException::class.java) {
            BackupCrypto.decrypt(flippedCipher, "pw")
        }

        // Flipped bit in salt
        val flippedSalt = encrypted.copyOf()
        flippedSalt[10] = (flippedSalt[10].toInt() xor 0x80).toByte()
        assertThrows(BackupCryptoException::class.java) {
            BackupCrypto.decrypt(flippedSalt, "pw")
        }

        // Flipped bit in IV
        val flippedIv = encrypted.copyOf()
        flippedIv[26] = (flippedIv[26].toInt() xor 0x40).toByte()
        assertThrows(BackupCryptoException::class.java) {
            BackupCrypto.decrypt(flippedIv, "pw")
        }

        // Corrupted magic header
        val badMagic = encrypted.copyOf()
        badMagic[0] = 'X'.code.toByte()
        assertFalse(BackupCrypto.isEncrypted(badMagic))
        assertThrows(BackupCryptoException::class.java) {
            BackupCrypto.decrypt(badMagic, "pw")
        }
    }

    @Test
    fun isEncryptedDetectsOnlyValidMagicPrefix() {
        assertFalse(BackupCrypto.isEncrypted(ByteArray(0)))
        assertFalse(BackupCrypto.isEncrypted("NCHATBKP".toByteArray(Charsets.US_ASCII)))
        assertFalse(BackupCrypto.isEncrypted(byteArrayOf(0x50, 0x4B, 0x03, 0x04)))
        assertTrue(BackupCrypto.isEncrypted("NCHATBKP1".toByteArray(Charsets.US_ASCII)))
        assertTrue(BackupCrypto.isEncrypted("NCHATBKP1extra".toByteArray(Charsets.US_ASCII)))
    }
}
