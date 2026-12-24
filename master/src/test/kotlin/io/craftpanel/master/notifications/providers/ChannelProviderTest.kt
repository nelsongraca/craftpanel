package io.craftpanel.master.notifications.providers

import io.craftpanel.master.auth.ScopeType
import io.craftpanel.master.notifications.AlertNotification
import io.craftpanel.master.notifications.NotificationChannelConfig
import io.craftpanel.master.notifications.NotificationChannelRow
import io.craftpanel.master.notifications.NotificationChannelScope
import io.craftpanel.master.notifications.NotificationChannelScopeType
import io.craftpanel.master.notifications.NotificationChannelType
import io.craftpanel.master.notifications.ResolvedChannel
import io.craftpanel.master.service.UnprocessableException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.uuid.Uuid

class ChannelProviderTest :
    FunSpec({

        val providers = ChannelProviders()
        val json = Json { encodeDefaults = true }

        fun channel(type: NotificationChannelType, url: String = "https://example.test/hook", secretEncrypted: String? = "enc", config: NotificationChannelConfig = NotificationChannelConfig()) =
            NotificationChannelRow(
                id = Uuid.random(),
                type = type,
                name = "test",
                url = url,
                secretEncrypted = secretEncrypted,
                config = config,
                enabled = true,
                scopes = listOf(NotificationChannelScope(NotificationChannelScopeType.ALL_SERVERS, null)),
                lastError = null,
                lastSuccessAt = null
            )

        fun notification() = AlertNotification(
            eventId = "e1",
            thresholdId = "t1",
            scope = ScopeType.SERVER,
            scopeId = Uuid.random(),
            scopeLabel = "SERVER",
            targetName = "My Server",
            networkId = Uuid.random(),
            networkName = "Survival",
            metric = "ram_percent",
            message = "high ram",
            firedAt = "2026-01-01T00:00:00Z",
            resolvedAt = null,
            urlPath = "/servers/1"
        )

        test("registry has a provider for every channel type") {
            ChannelProviders.defaultProviders().map { it.type } shouldContainExactlyInAnyOrder NotificationChannelType.entries.toList()
        }

        test("generic prepare validates URL and secret directives") {
            val provider = providers.providerFor(NotificationChannelType.GENERIC)
            shouldThrow<UnprocessableException> { provider.prepare(null, ChannelInput()) }

            val created = provider.prepare(null, ChannelInput(url = " https://hook.test/x ", secret = "hmac-key"))
            created.url shouldBe "https://hook.test/x"
            created.secret shouldBe SecretDirective.Set("hmac-key")

            val existing = channel(NotificationChannelType.GENERIC, url = created.url)
            provider.prepare(existing, ChannelInput(url = "https://other.test/y")).let {
                it.url shouldBe "https://other.test/y"
                it.secret shouldBe SecretDirective.KeepExisting
            }
            provider.prepare(existing, ChannelInput(clearSecret = true)).secret shouldBe SecretDirective.Clear
            provider.prepare(existing, ChannelInput(secret = "new", clearSecret = true)).secret shouldBe SecretDirective.Set("new")
            shouldThrow<UnprocessableException> {
                provider.prepare(existing, ChannelInput(url = "ftp://nope"))
            }
        }

        test("discord and slack store only the webhook origin while the secret keeps the full URL") {
            for (type in listOf(NotificationChannelType.DISCORD, NotificationChannelType.SLACK)) {
                val provider = providers.providerFor(type)
                val full = "https://discord.com/api/webhooks/1/token"
                val created = provider.prepare(null, ChannelInput(secret = full))
                created.url shouldBe "https://discord.com"
                created.secret shouldBe SecretDirective.Set(full)

                shouldThrow<UnprocessableException> { provider.prepare(null, ChannelInput()) }
            }
        }

        test("webhook update keeps the existing secret, replaces on new secret, and rejects clear") {
            val provider = providers.providerFor(NotificationChannelType.DISCORD)
            val existing = channel(NotificationChannelType.DISCORD, url = "https://discord.com", secretEncrypted = "enc")
            provider.prepare(existing, ChannelInput(secret = null)).secret shouldBe SecretDirective.KeepExisting
            shouldThrow<UnprocessableException> {
                provider.prepare(existing, ChannelInput(clearSecret = true))
            }

            val replaced = provider.prepare(existing, ChannelInput(secret = "https://discord.com/api/webhooks/2/new"))
            replaced.url shouldBe "https://discord.com"
            replaced.secret shouldBe SecretDirective.Set("https://discord.com/api/webhooks/2/new")

            val noSecret = channel(NotificationChannelType.DISCORD, url = "https://discord.com", secretEncrypted = null)
            shouldThrow<UnprocessableException> { provider.prepare(noSecret, ChannelInput()) }
        }

        test("webhook resolve prefers the decrypted secret and falls back to the stored URL") {
            val provider = providers.providerFor(NotificationChannelType.SLACK)
            val row = channel(NotificationChannelType.SLACK, url = "https://hooks.slack.com")

            val fromSecret = provider.resolve(row, "https://hooks.slack.com/services/x").shouldBeInstanceOf<ResolvedChannelResult.Ready>()
            fromSecret.channel.url shouldBe "https://hooks.slack.com/services/x"

            val fallback = provider.resolve(row, null).shouldBeInstanceOf<ResolvedChannelResult.Ready>()
            fallback.channel.url shouldBe "https://hooks.slack.com"

            provider.resolve(channel(NotificationChannelType.SLACK, url = ""), null)
                .shouldBeInstanceOf<ResolvedChannelResult.Unusable>()
        }

        test("gotify prepare requires a URL and manages secret directives") {
            val provider = providers.providerFor(NotificationChannelType.GOTIFY)
            shouldThrow<UnprocessableException> { provider.prepare(null, ChannelInput()) }

            val created = provider.prepare(null, ChannelInput(url = "https://gotify.test/", secret = "app-token"))
            created.url shouldBe "https://gotify.test/"
            created.secret shouldBe SecretDirective.Set("app-token")

            val existing = channel(NotificationChannelType.GOTIFY, url = created.url)
            val updated = provider.prepare(existing, ChannelInput(url = "https://other.test"))
            updated.url shouldBe "https://other.test"
            updated.secret shouldBe SecretDirective.KeepExisting

            provider.resolve(channel(NotificationChannelType.GOTIFY, url = ""), null)
                .shouldBeInstanceOf<ResolvedChannelResult.Unusable>()
        }

        test("ntfy normalizes the topic, defaults the URL, and resolves readiness") {
            val provider = providers.providerFor(NotificationChannelType.NTFY)
            shouldThrow<UnprocessableException> { provider.prepare(null, ChannelInput()) }
            shouldThrow<UnprocessableException> {
                provider.prepare(null, ChannelInput(config = NotificationChannelConfig(topic = "bad topic")))
            }

            val created = provider.prepare(null, ChannelInput(config = NotificationChannelConfig(topic = " alerts ", priority = 4)))
            created.url shouldBe "https://ntfy.sh"
            created.config.topic shouldBe "alerts"
            created.config.priority shouldBe 4

            val existing = channel(NotificationChannelType.NTFY, url = created.url, config = created.config)
            val updated = provider.prepare(existing, ChannelInput(url = "https://ntfy.internal", config = NotificationChannelConfig(topic = "ops")))
            updated.url shouldBe "https://ntfy.internal"
            updated.config.topic shouldBe "ops"
            shouldThrow<UnprocessableException> { provider.prepare(existing, ChannelInput(config = NotificationChannelConfig(topic = null))) }

            provider.resolve(channel(NotificationChannelType.NTFY, config = NotificationChannelConfig()), null)
                .shouldBeInstanceOf<ResolvedChannelResult.Unusable>()
        }

        test("provider request builders preserve generic HMAC, gotify header and ntfy topic path") {
            val notification = notification()
            val generic = providers.providerFor(NotificationChannelType.GENERIC).buildRequest(
                ResolvedChannel(Uuid.random(), NotificationChannelType.GENERIC, "g", "https://hook.test", "secret", NotificationChannelConfig()),
                notification,
                json
            )
            generic.headers["X-CraftPanel-Signature"] shouldBe "sha256=" + ChannelSupport.hmacSha256Hex("secret", generic.body)

            val gotify = providers.providerFor(NotificationChannelType.GOTIFY).buildRequest(
                ResolvedChannel(Uuid.random(), NotificationChannelType.GOTIFY, "g", "https://gotify.test/", "token", NotificationChannelConfig()),
                notification,
                json
            )
            gotify.url shouldBe "https://gotify.test/message"
            gotify.headers["X-Gotify-Key"] shouldBe "token"
            json.parseToJsonElement(gotify.body).jsonObject["priority"]!!.jsonPrimitive.int shouldBe 8

            val ntfy = providers.providerFor(NotificationChannelType.NTFY).buildRequest(
                ResolvedChannel(
                    Uuid.random(),
                    NotificationChannelType.NTFY,
                    "n",
                    "https://ntfy.test",
                    null,
                    NotificationChannelConfig(topic = "craft_alerts", priority = 3)
                ),
                notification,
                json
            )
            ntfy.url shouldBe "https://ntfy.test/craft_alerts"
            ntfy.body shouldContain "high ram"
        }
    })
