package io.craftpanel.master.notifications

import io.craftpanel.master.auth.ScopeType
import io.craftpanel.master.crypto.SecretCipher
import io.craftpanel.master.service.EncryptedSettingValue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlin.uuid.Uuid

class NotificationChannelSenderTest :
    FunSpec({

        val cipher = SecretCipher(ByteArray(32) { 9 })
        val json = Json { encodeDefaults = true }

        fun channel(type: NotificationChannelType = NotificationChannelType.GENERIC, secret: String? = null, config: NotificationChannelConfig = NotificationChannelConfig()) = NotificationChannelRow(
            id = Uuid.random(),
            networkId = Uuid.random(),
            type = type,
            name = "test",
            url = "https://example.test/hook",
            secretEncrypted = secret?.let { EncryptedSettingValue.encrypt(cipher, it) },
            config = config,
            enabled = true,
            includeNodeAlerts = false,
            lastError = null,
            lastSuccessAt = null
        )

        fun notification() = AlertNotification(
            eventId = "e1",
            thresholdId = "t1",
            scope = ScopeType.SERVER,
            scopeId = Uuid.random(),
            scopeLabel = "SERVER",
            targetName = "server",
            networkId = Uuid.random(),
            networkName = "net",
            metric = "cpu",
            message = "high cpu",
            firedAt = "2026-01-01T00:00:00Z",
            resolvedAt = null,
            urlPath = "/servers/1"
        )

        test("retries a 5xx and succeeds") {
            var attempts = 0
            val client = HttpClient(MockEngine) {
                engine {
                    addHandler {
                        attempts += 1
                        if (attempts < 2) respond("", HttpStatusCode.InternalServerError) else respond("", HttpStatusCode.NoContent)
                    }
                }
            }
            val sender = NotificationChannelSender(cipher, json, client, retryDelaysMs = listOf(0))
            sender.send(channel(), notification()) shouldBe DeliveryOutcome.Success
            attempts shouldBe 2
        }

        test("does not retry a 4xx") {
            var attempts = 0
            val client = HttpClient(MockEngine) {
                engine {
                    addHandler {
                        attempts += 1
                        respond("bad", HttpStatusCode.BadRequest)
                    }
                }
            }
            val sender = NotificationChannelSender(cipher, json, client, retryDelaysMs = listOf(0, 0))
            val outcome = sender.send(channel(), notification())
            outcome.shouldBeInstanceOf<DeliveryOutcome.Failure>()
            (outcome as DeliveryOutcome.Failure).retryable shouldBe false
            attempts shouldBe 1
        }

        test("refuses to send ntfy without a topic") {
            val client = HttpClient(MockEngine) { engine { addHandler { respond("", HttpStatusCode.NoContent) } } }
            val sender = NotificationChannelSender(cipher, json, client, retryDelaysMs = emptyList())
            val outcome = sender.send(channel(NotificationChannelType.NTFY), notification())
            outcome.shouldBeInstanceOf<DeliveryOutcome.Failure>()
        }

        test("generic deliveries are signed when a secret is set") {
            var signature: String? = null
            val client = HttpClient(MockEngine) {
                engine {
                    addHandler { request ->
                        signature = request.headers["X-CraftPanel-Signature"]
                        respond("", HttpStatusCode.NoContent)
                    }
                }
            }
            val sender = NotificationChannelSender(cipher, json, client, retryDelaysMs = emptyList())
            sender.send(channel(secret = "sign-me"), notification()) shouldBe DeliveryOutcome.Success
            (signature != null) shouldBe true
        }
    })
