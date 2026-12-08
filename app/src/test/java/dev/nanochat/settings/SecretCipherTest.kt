package dev.nanochat.settings

import java.util.Base64
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SecretCipherTest {

    private fun generateKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun `encrypt and decrypt round trip with enc v1 prefix`() {
        val key = generateKey()
        val cipher = AesGcmKeyCipher { key }
        val secret = "BSA_test_brave_key_1234567890"

        val encrypted = cipher.encrypt(secret)
        assertTrue(encrypted.startsWith("enc:v1:"))
        assertNotEquals(secret, encrypted)
        assertEquals(secret, cipher.decrypt(encrypted))
    }

    @Test
    fun `randomized IV produces distinct ciphertexts for same plaintext`() {
        val key = generateKey()
        val cipher = AesGcmKeyCipher { key }
        val secret = "same-plaintext-key"

        val first = cipher.encrypt(secret)
        val second = cipher.encrypt(secret)
        assertNotEquals(first, second)
        assertEquals(secret, cipher.decrypt(first))
        assertEquals(secret, cipher.decrypt(second))
    }

    @Test
    fun `empty string stays empty on encrypt and decrypt`() {
        val cipher = AesGcmKeyCipher(::generateKey)
        assertEquals("", cipher.encrypt(""))
        assertEquals("", cipher.decrypt(""))
    }

    @Test
    fun `legacy plaintext passes through decrypt unchanged`() {
        val cipher = AesGcmKeyCipher(::generateKey)
        assertEquals("legacy_plaintext_key", cipher.decrypt("legacy_plaintext_key"))
    }

    @Test
    fun `tampered ciphertext bad Base64 and truncated payloads return empty string`() {
        val key = generateKey()
        val cipher = AesGcmKeyCipher { key }
        val valid = cipher.encrypt("top-secret-key")

        // Flip a byte in the ciphertext payload
        val raw = Base64.getDecoder().decode(valid.removePrefix("enc:v1:"))
        raw[raw.lastIndex] = (raw[raw.lastIndex].toInt() xor 0xFF).toByte()
        val tampered = "enc:v1:" + Base64.getEncoder().encodeToString(raw)
        assertEquals("", cipher.decrypt(tampered))

        // Decrypt with a different key (simulating invalidated keystore key)
        val otherCipher = AesGcmKeyCipher { generateKey() }
        assertEquals("", otherCipher.decrypt(valid))

        // Invalid Base64
        assertEquals("", cipher.decrypt("enc:v1:!!!not-base64!!!"))

        // Empty payload after prefix
        assertEquals("", cipher.decrypt("enc:v1:"))

        // Truncated payload (too short for IV + tag)
        val shortPayload = "enc:v1:" + Base64.getEncoder().encodeToString(byteArrayOf(12, 1, 2, 3))
        assertEquals("", cipher.decrypt(shortPayload))

        // Out-of-range IV length
        val badIvLen = "enc:v1:" + Base64.getEncoder().encodeToString(ByteArray(40) { if (it == 0) 8 else 1 })
        assertEquals("", cipher.decrypt(badIvLen))
    }

    @Test
    fun `sanitizeTemperature clamps finite values and rejects non-finite`() {
        assertNull(sanitizeTemperature(null))
        assertNull(sanitizeTemperature(Float.NaN))
        assertNull(sanitizeTemperature(Float.POSITIVE_INFINITY))
        assertNull(sanitizeTemperature(Float.NEGATIVE_INFINITY))
        assertEquals(0f, sanitizeTemperature(-1f))
        assertEquals(0f, sanitizeTemperature(0f))
        assertEquals(0.7f, sanitizeTemperature(0.7f))
        assertEquals(2f, sanitizeTemperature(2f))
        assertEquals(2f, sanitizeTemperature(5f))
    }
}
