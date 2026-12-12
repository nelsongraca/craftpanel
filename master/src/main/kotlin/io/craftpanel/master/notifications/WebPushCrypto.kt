package io.craftpanel.master.notifications

import org.bouncycastle.jce.interfaces.ECPrivateKey
import org.bouncycastle.jce.interfaces.ECPublicKey
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Security
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/**
 * VAPID key encoding/decoding shared by the key provider and the push transport. Web Push wants
 * URL-safe base64 with no padding: 65-byte uncompressed P-256 point for the public key and the
 * 32-byte scalar for the private key.
 */
object WebPushCrypto {

    private const val CURVE = "secp256r1"
    private const val RAW_KEY_BYTES = 32

    init {
        ensureProvider()
    }

    fun ensureProvider() {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(BouncyCastleProvider())
        }
    }

    data class GeneratedKeys(val publicKey: String, val privateKey: String)

    fun generate(): GeneratedKeys {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec(CURVE))
        val pair = generator.generateKeyPair()
        val public = pair.public as java.security.interfaces.ECPublicKey
        val private = pair.private as java.security.interfaces.ECPrivateKey
        val x = fixedLength(public.w.affineX)
        val y = fixedLength(public.w.affineY)
        val point = byteArrayOf(0x04) + x + y
        return GeneratedKeys(
            publicKey = base64Url(point),
            privateKey = base64Url(fixedLength(private.s))
        )
    }

    /**
     * True when [privateKey] derives [publicKey]. Invalid/undecodable keys return false rather than
     * throwing so a bad config can fall back to a freshly generated pair.
     */
    fun verifyPair(publicKey: String, privateKey: String): Boolean = runCatching {
        ensureProvider()
        val private = nl.martijndwars.webpush.Utils.loadPrivateKey(privateKey) as ECPrivateKey
        val derived = nl.martijndwars.webpush.Utils.encode(nl.martijndwars.webpush.Utils.loadPublicKey(private))
        val supplied = nl.martijndwars.webpush.Utils.encode(nl.martijndwars.webpush.Utils.loadPublicKey(publicKey) as ECPublicKey)
        MessageDigest.isEqual(derived, supplied)
    }.getOrDefault(false)

    fun isValidPublicKey(publicKey: String): Boolean = runCatching {
        ensureProvider()
        nl.martijndwars.webpush.Utils.loadPublicKey(publicKey)
        true
    }.getOrDefault(false)

    fun base64Url(bytes: ByteArray): String = Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(bytes)

    private fun fixedLength(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val trimmed = raw.dropWhile { it == 0.toByte() }.toByteArray()
        return when {
            trimmed.size == RAW_KEY_BYTES -> trimmed
            trimmed.size < RAW_KEY_BYTES -> ByteArray(RAW_KEY_BYTES - trimmed.size) + trimmed
            else -> trimmed.copyOfRange(trimmed.size - RAW_KEY_BYTES, trimmed.size)
        }
    }
}
