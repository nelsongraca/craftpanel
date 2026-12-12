package io.craftpanel.master.notifications

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class WebPushCryptoTest :
    FunSpec({

        test("generates a matching P-256 keypair") {
            val keys = WebPushCrypto.generate()
            // Uncompressed point: 0x04 + 32-byte X + 32-byte Y → base64url of 65 bytes = 87 chars.
            keys.publicKey.length shouldBe 87
            keys.privateKey.length shouldBe 43
            WebPushCrypto.verifyPair(keys.publicKey, keys.privateKey) shouldBe true
        }

        test("rejects a mismatched pair") {
            val first = WebPushCrypto.generate()
            val second = WebPushCrypto.generate()
            WebPushCrypto.verifyPair(first.publicKey, second.privateKey) shouldBe false
        }

        test("rejects malformed keys without throwing") {
            WebPushCrypto.verifyPair("not-a-key", "also-not-a-key") shouldBe false
            WebPushCrypto.isValidPublicKey("not-a-key") shouldBe false
        }
    })
