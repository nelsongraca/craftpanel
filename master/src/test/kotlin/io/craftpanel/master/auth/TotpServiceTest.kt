package io.craftpanel.master.auth

import io.craftpanel.master.crypto.SecretCipher
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe

class TotpServiceTest :
    FunSpec({

        fun service(keyByte: Byte = 0x42) = TotpService(SecretCipher(ByteArray(32) { keyByte }))

        test("generates ten distinct eight-digit numeric recovery codes") {
            val codes = service().generateRecoveryCodes()
            codes.size shouldBe 10
            codes.toSet().size shouldBe 10
            codes.forEach {
                it.length shouldBe 8
                it.all(Char::isDigit) shouldBe true
            }
        }

        test("recovery code hash is 64-char lowercase HMAC hex distinct from legacy SHA-256") {
            val totp = service()
            val code = "12345678"
            val hmac = totp.hashRecoveryCode(code)
            val legacy = totp.hashLegacyRecoveryCode(code)

            hmac.length shouldBe 64
            hmac shouldBe hmac.lowercase()
            hmac.all { it in '0'..'9' || it in 'a'..'f' } shouldBe true
            hmac shouldNotBe legacy
            totp.hashRecoveryCode(code) shouldBe hmac
        }

        test("recovery code hash is keyed by the cipher key") {
            service(0x42).hashRecoveryCode("12345678") shouldNotBe service(0x43).hashRecoveryCode("12345678")
        }
    })
