package io.craftpanel.master.notifications

import io.craftpanel.master.auth.ScopeType
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.uuid.Uuid

class ChannelPayloadsTest :
    FunSpec({

        val json = Json { encodeDefaults = true }
        val networkId = Uuid.random()
        val serverId = Uuid.random()

        fun notification(resolved: Boolean = false) = AlertNotification(
            eventId = "event-1",
            thresholdId = "threshold-1",
            scope = ScopeType.SERVER,
            scopeId = serverId,
            scopeLabel = "SERVER",
            targetName = "My Server",
            networkId = networkId,
            networkName = "Survival",
            metric = "ram_percent",
            message = "My Server: ram_percent at 92.5%",
            firedAt = "2026-01-01T00:00:00Z",
            resolvedAt = if (resolved) "2026-01-01T01:00:00Z" else null,
            urlPath = "/servers/$serverId"
        )

        fun channel(type: NotificationChannelType, url: String, secret: String? = null, config: NotificationChannelConfig = NotificationChannelConfig()) = ResolvedChannel(
            id = Uuid.random(),
            networkId = networkId,
            type = type,
            name = "test",
            url = url,
            secret = secret,
            config = config
        )

        test("generic webhook includes a deterministic HMAC signature") {
            val request = ChannelPayloads.build(channel(NotificationChannelType.GENERIC, "https://example.test/hook", "s3cret"), notification(), json)
            request.headers["X-CraftPanel-Signature"] shouldBe "sha256=" + ChannelPayloads.hmacSha256Hex("s3cret", request.body)
            val body = json.parseToJsonElement(request.body).jsonObject
            body["event"]!!.jsonPrimitive.content shouldBe "alert.fired"
            body["alert"]!!.jsonObject["message"]!!.jsonPrimitive.content shouldBe "My Server: ram_percent at 92.5%"
            body["network"]!!.jsonObject["name"]!!.jsonPrimitive.content shouldBe "Survival"
        }

        test("generic webhook omits the signature when no secret is configured") {
            val request = ChannelPayloads.build(channel(NotificationChannelType.GENERIC, "https://example.test/hook"), notification(), json)
            request.headers.containsKey("X-CraftPanel-Signature") shouldBe false
        }

        test("discord embeds title, description and resolution colour") {
            val request = ChannelPayloads.build(channel(NotificationChannelType.DISCORD, "https://discord.com/api/webhooks/1/token"), notification(resolved = true), json)
            val body = json.parseToJsonElement(request.body).jsonObject
            body["username"]!!.jsonPrimitive.content shouldBe "CraftPanel"
            val embed = body["embeds"]!!.let { it as kotlinx.serialization.json.JsonArray }[0].jsonObject
            embed["title"]!!.jsonPrimitive.content shouldBe "Resolved: My Server"
            embed["color"]!!.jsonPrimitive.int shouldBe 0x4ADE80
        }

        test("gotify posts to /message with the app token header") {
            val request = ChannelPayloads.build(
                channel(NotificationChannelType.GOTIFY, "https://gotify.example.test/", "app-token"),
                notification(),
                json
            )
            request.url shouldBe "https://gotify.example.test/message"
            request.headers["X-Gotify-Key"] shouldBe "app-token"
            val body = json.parseToJsonElement(request.body).jsonObject
            body["title"]!!.jsonPrimitive.content shouldBe "Alert: My Server"
            body["priority"]!!.jsonPrimitive.content shouldBe "8"
        }

        test("ntfy sets topic path, priority and auth headers") {
            val request = ChannelPayloads.build(
                channel(
                    NotificationChannelType.NTFY,
                    "https://ntfy.sh",
                    "tk_123",
                    NotificationChannelConfig(topic = "craft alerts", priority = 4)
                ),
                notification(),
                json
            )
            request.url shouldBe "https://ntfy.sh/craft%20alerts"
            request.headers["Priority"] shouldBe "4"
            request.headers["Tags"] shouldBe "warning"
            request.headers["Authorization"] shouldBe "Bearer tk_123"
            request.body shouldContain "ram_percent at 92.5%"
        }

        test("slack sends a formatted text payload") {
            val request = ChannelPayloads.build(channel(NotificationChannelType.SLACK, "https://hooks.slack.com/services/x"), notification(), json)
            request.url shouldStartWith "https://hooks.slack.com"
            request.body shouldContain "My Server"
        }
    })
