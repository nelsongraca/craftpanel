package io.craftpanel.master.crypto

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class SecretCipher(private val key: ByteArray) {

    init {
        require(key.size == 32) { "Encryption key must be 32 bytes (256 bits), got ${key.size}" }
    }

    fun encrypt(plain: String): String {
        val nonce = ByteArray(NONCE_LEN).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance(CIPHER)
        val spec = GCMParameterSpec(TAG_LEN_BITS, nonce)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), spec)
        val ciphertext = cipher.doFinal(plain.encodeToByteArray())
        val combined = ByteArray(NONCE_LEN + ciphertext.size)
        System.arraycopy(nonce, 0, combined, 0, NONCE_LEN)
        System.arraycopy(ciphertext, 0, combined, NONCE_LEN, ciphertext.size)
        return Base64.getEncoder().encodeToString(combined)
    }

    fun decrypt(stored: String): String {
        val combined = Base64.getDecoder().decode(stored)
        require(combined.size >= NONCE_LEN + TAG_LEN_MIN) {
            "Ciphertext too short: ${combined.size} bytes"
        }
        val nonce = combined.copyOfRange(0, NONCE_LEN)
        val ciphertext = combined.copyOfRange(NONCE_LEN, combined.size)
        val cipher = Cipher.getInstance(CIPHER)
        val spec = GCMParameterSpec(TAG_LEN_BITS, nonce)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), spec)
        return cipher.doFinal(ciphertext).decodeToString()
    }

    /**
     * Derives a dedicated 32-byte HMAC key from this cipher's key via HKDF-SHA256 using
     * [info] as the domain-separation label. Subkeys derived with different labels are
     * independent, so callers never reuse the raw AES-GCM key for another purpose.
     */
    fun deriveHmacKey(info: String): ByteArray {
        val salt = ByteArray(HKDF_HASH_LEN)
        val prk = hmacSha256(salt, key)
        val infoBytes = info.encodeToByteArray()
        val output = ByteArray(HKDF_HASH_LEN)
        var previous = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < output.size) {
            val mac = Mac.getInstance(HMAC_ALGORITHM)
            mac.init(SecretKeySpec(prk, HMAC_ALGORITHM))
            mac.update(previous)
            mac.update(infoBytes)
            mac.update(counter.toByte())
            previous = mac.doFinal()
            val copyLen = minOf(previous.size, output.size - offset)
            System.arraycopy(previous, 0, output, offset, copyLen)
            offset += copyLen
            counter++
        }
        return output
    }

    private fun hmacSha256(hmacKey: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(hmacKey, HMAC_ALGORITHM))
        return mac.doFinal(data)
    }

    companion object {
        private const val CIPHER = "AES/GCM/NoPadding"
        private const val NONCE_LEN = 12
        private const val TAG_LEN_BITS = 128
        private const val TAG_LEN_MIN = 16
        private const val HMAC_ALGORITHM = "HmacSHA256"
        private const val HKDF_HASH_LEN = 32
    }
}
