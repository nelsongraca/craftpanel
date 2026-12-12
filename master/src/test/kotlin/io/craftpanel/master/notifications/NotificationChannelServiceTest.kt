package io.craftpanel.master.notifications

import io.craftpanel.master.TestDatabase
import io.craftpanel.master.auth.ScopeType
import io.craftpanel.master.crypto.SecretCipher
import io.craftpanel.master.database.schema.Nodes
import io.craftpanel.master.database.schema.ServerNetworks
import io.craftpanel.master.database.schema.Servers
import io.craftpanel.master.service.ConflictException
import io.craftpanel.master.service.UnprocessableException
import io.craftpanel.master.service.repo.impl.NetworkRepositoryImpl
import io.craftpanel.master.service.repo.impl.NotificationChannelRepositoryImpl
import io.craftpanel.master.service.repo.impl.ServerRepositoryImpl
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

class NotificationChannelServiceTest :
    FunSpec({

        val channelRepository = NotificationChannelRepositoryImpl()
        val networkRepository = NetworkRepositoryImpl()
        val serverRepository = ServerRepositoryImpl()
        val cipher = SecretCipher(ByteArray(32) { 7 })
        val httpClient = HttpClient(MockEngine) {
            engine {
                addHandler { respond("", HttpStatusCode.NoContent) }
            }
        }
        val sender = NotificationChannelSender(cipher, Json { encodeDefaults = true }, httpClient, retryDelaysMs = emptyList())
        val router = NetworkChannelRouter(channelRepository, serverRepository, sender)
        val service = NotificationChannelService(channelRepository, networkRepository, cipher, router)

        beforeTest {
            TestDatabase.initIfNeeded()
            TestDatabase.reset()
        }

        fun createNetwork(name: String = "network-${Uuid.random()}"): Uuid = transaction {
            ServerNetworks.insert { it[ServerNetworks.name] = name }[ServerNetworks.id].value
        }

        fun createNode(): Uuid = transaction {
            Nodes.insert {
                it[Nodes.hostname] = "node-${Uuid.random()}"
                it[Nodes.displayName] = "node"
                it[Nodes.publicIp] = "1.2.3.4"
                it[Nodes.privateIp] = "10.0.0.1"
                it[Nodes.tokenHash] = Uuid.random().toString().repeat(2).take(64)
                it[Nodes.status] = "ACTIVE"
            }[Nodes.id].value
        }

        fun createServer(nodeId: Uuid, networkId: Uuid): Uuid = transaction {
            Servers.insert {
                it[Servers.nodeId] = nodeId
                it[Servers.networkId] = networkId
                it[Servers.name] = "server-${Uuid.random()}"
                it[Servers.hostPort] = 25565
                it[Servers.memoryMb] = 1024
            }[Servers.id].value
        }

        fun discordRequest(name: String = "Discord") = CreateNotificationChannelRequest(
            type = NotificationChannelType.DISCORD,
            name = name,
            secret = "https://discord.com/api/webhooks/123456/very-secret-token"
        )

        test("discord webhook URLs are stored encrypted and only the origin is returned") {
            val networkId = createNetwork()
            val created = service.create(networkId, discordRequest())

            created.url shouldBe "https://discord.com"
            created.hasSecret shouldBe true
            val stored = channelRepository.findById(Uuid.parse(created.id))!!.secretEncrypted!!
            stored shouldStartWith "enc:v1:"
            stored shouldNotContain "very-secret-token"
        }

        test("duplicate channel names are rejected case-insensitively") {
            val networkId = createNetwork()
            service.create(networkId, discordRequest("Alerts"))
            shouldThrow<ConflictException> { service.create(networkId, discordRequest("alerts")) }
        }

        test("ntfy requires a topic and defaults the server URL") {
            val networkId = createNetwork()
            shouldThrow<UnprocessableException> {
                service.create(
                    networkId,
                    CreateNotificationChannelRequest(type = NotificationChannelType.NTFY, name = "ntfy")
                )
            }
            val created = service.create(
                networkId,
                CreateNotificationChannelRequest(
                    type = NotificationChannelType.NTFY,
                    name = "ntfy",
                    config = NotificationChannelConfig(topic = "craftpanel")
                )
            )
            created.url shouldBe "https://ntfy.sh"
        }

        test("clearing a discord secret is rejected because the webhook URL is mandatory") {
            val networkId = createNetwork()
            val created = service.create(networkId, discordRequest())
            shouldThrow<UnprocessableException> {
                service.update(
                    networkId,
                    Uuid.parse(created.id),
                    UpdateNotificationChannelRequest(clearSecret = true)
                )
            }
        }

        test("update can replace a secret without exposing it") {
            val networkId = createNetwork()
            val created = service.create(
                networkId,
                CreateNotificationChannelRequest(
                    type = NotificationChannelType.GENERIC,
                    name = "Generic",
                    url = "https://example.test/hook",
                    secret = "first"
                )
            )
            val updated = service.update(
                networkId,
                Uuid.parse(created.id),
                UpdateNotificationChannelRequest(secret = "second")
            )
            updated.hasSecret shouldBe true
            service.list(networkId).single().hasSecret shouldBe true
        }

        test("server alerts route only to the server's network channels") {
            val networkA = createNetwork()
            val networkB = createNetwork()
            val node = createNode()
            createServer(node, networkA)
            val channelA = service.create(networkA, discordRequest("A"))
            service.create(networkB, discordRequest("B"))

            val notification = AlertNotification(
                eventId = "e1", thresholdId = "t1", scope = ScopeType.SERVER, scopeId = Uuid.random(),
                scopeLabel = "SERVER", targetName = "srv", networkId = networkA, networkName = "A",
                metric = "cpu", message = "high", firedAt = "2026-01-01T00:00:00Z", resolvedAt = null, urlPath = "/servers/1"
            )
            router.channelsFor(notification).map { it.id.toString() } shouldContainExactlyInAnyOrder listOf(channelA.id)
        }

        test("node alerts reach only opted-in channels of networks that host a server on the node") {
            val networkA = createNetwork()
            val networkB = createNetwork()
            val node = createNode()
            createServer(node, networkA)

            val optedInA = channelRepository.create(
                networkId = networkA,
                type = NotificationChannelType.GENERIC,
                name = "A-node",
                url = "https://example.test/a",
                secretEncrypted = null,
                config = NotificationChannelConfig(),
                includeNodeAlerts = true
            )
            channelRepository.create(
                networkId = networkA,
                type = NotificationChannelType.GENERIC,
                name = "A-no-node",
                url = "https://example.test/a2",
                secretEncrypted = null,
                config = NotificationChannelConfig(),
                includeNodeAlerts = false
            )
            channelRepository.create(
                networkId = networkB,
                type = NotificationChannelType.GENERIC,
                name = "B-node",
                url = "https://example.test/b",
                secretEncrypted = null,
                config = NotificationChannelConfig(),
                includeNodeAlerts = true
            )

            val notification = AlertNotification(
                eventId = "e2", thresholdId = "t2", scope = ScopeType.NODE, scopeId = node,
                scopeLabel = "NODE", targetName = "node", networkId = null, networkName = null,
                metric = "ram", message = "high", firedAt = "2026-01-01T00:00:00Z", resolvedAt = null, urlPath = "/nodes/1"
            )
            router.channelsFor(notification).map { it.id } shouldContainExactlyInAnyOrder listOf(optedInA.id)
        }
    })
