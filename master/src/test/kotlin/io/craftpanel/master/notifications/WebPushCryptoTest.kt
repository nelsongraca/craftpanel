package io.craftpanel.master.notifications

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import nl.martijndwars.webpush.Encoding
import nl.martijndwars.webpush.Notification
import nl.martijndwars.webpush.PushService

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

        test("prepares a VAPID request with the patched jose4j") {
            // Exercises the jose4j 0.9.x upgrade without a network call: VAPID signing + payload
            // encryption happen inside preparePost().
            WebPushCrypto.ensureProvider()
            val serverKeys = WebPushCrypto.generate()
            val clientKeys = WebPushCrypto.generate()
            val auth = WebPushCrypto.base64Url(ByteArray(16) { 7 })
            val service = PushService(serverKeys.publicKey, serverKeys.privateKey, "mailto:test@example.com")
            val notification = Notification(
                "https://fcm.googleapis.com/fcm/send/abc",
                clientKeys.publicKey,
                auth,
                """{"title":"test"}"""
            )

            val post = service.preparePost(notification, Encoding.AES128GCM)

            post.getFirstHeader("Authorization").shouldNotBeNull()
                .value shouldStartWith "vapid t="
            post.getFirstHeader("Content-Encoding").shouldNotBeNull()
                .value shouldBe "aes128gcm"
        }
    })
