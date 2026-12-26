package io.craftpanel.master.auth

import dev.samstevens.totp.code.*
import dev.samstevens.totp.qr.QrDataFactory
import dev.samstevens.totp.qr.ZxingPngQrGenerator
import dev.samstevens.totp.secret.DefaultSecretGenerator
import dev.samstevens.totp.time.SystemTimeProvider
import io.craftpanel.master.crypto.SecretCipher
import io.craftpanel.master.util.CryptoUtils
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class TotpService(private val cipher: SecretCipher) {

    private val secretGenerator = DefaultSecretGenerator(SECRET_BYTES)
    private val random = SecureRandom()
    private val recoveryCodePepper: ByteArray = cipher.deriveHmacKey(RECOVERY_CODE_PEPPER_INFO)

    private val codeVerifier = DefaultCodeVerifier(DefaultCodeGenerator(), SystemTimeProvider()).apply {
        setAllowedTimePeriodDiscrepancy(1)
    }

    fun generateSecret(): String = secretGenerator.generate()

    fun createQrCodeDataUri(secret: String, email: String): String {
        val data = QrDataFactory(HashingAlgorithm.SHA1, DIGITS, PERIOD)
            .newBuilder()
            .label(email)
            .secret(secret)
            .issuer(ISSUER)
            .build()
        val generator = ZxingPngQrGenerator()
        generator.imageSize = QR_SIZE
        val image = generator.generate(data)
        return "data:${generator.imageMimeType};base64," + Base64.getEncoder().encodeToString(image)
    }

    fun validate(secret: String, code: String): Boolean = code.length == DIGITS &&
        code.all { it.isDigit() } &&
        codeVerifier.isValidCode(secret, code)

    fun generateRecoveryCodes(count: Int = RECOVERY_CODE_COUNT): List<String> {
        require(count in 0..RECOVERY_CODE_MAX) { "Recovery code count must be between 0 and $RECOVERY_CODE_MAX" }
        val codes = LinkedHashSet<String>()
        while (codes.size < count) {
            codes.add("%08d".format(Locale.ROOT, random.nextInt(RECOVERY_CODE_MAX)))
        }
        return codes.toList()
    }

    /** HMAC-SHA256 hex (64 chars) using a dedicated pepper derived from the cipher key. */
    fun hashRecoveryCode(code: String): String {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(recoveryCodePepper, HMAC_ALGORITHM))
        return HexFormat.of()
            .formatHex(mac.doFinal(code.encodeToByteArray()))
    }

    /** Legacy unsalted SHA-256 hex, kept only to consume rows created before the pepper was added. */
    fun hashLegacyRecoveryCode(code: String): String = CryptoUtils.sha256Hex(code)

    fun encryptSecret(plain: String): String = cipher.encrypt(plain)

    fun decryptSecret(stored: String): String = cipher.decrypt(stored)

    companion object {
        private const val ISSUER = "CraftPanel"
        private const val SECRET_BYTES = 20
        private const val DIGITS = 6
        private const val PERIOD = 30
        private const val QR_SIZE = 220
        private const val RECOVERY_CODE_COUNT = 10
        private const val RECOVERY_CODE_MAX = 100_000_000
        private const val RECOVERY_CODE_PEPPER_INFO = "craftpanel.recovery-code.pepper.v1"
        private const val HMAC_ALGORITHM = "HmacSHA256"
    }
}
