package io.craftpanel.master.routes

import io.craftpanel.master.*
import io.craftpanel.master.auth.*
import io.craftpanel.master.config.JwtConfig
import io.craftpanel.master.crypto.SecretCipher
import io.craftpanel.master.database.schema.Groups
import io.craftpanel.master.database.schema.ServerNetworks
import io.craftpanel.master.database.schema.UserGroupAssignments
import io.craftpanel.master.database.schema.Users
import io.craftpanel.master.notifications.NotificationChannelSender
import io.craftpanel.master.notifications.NotificationChannelService
import io.craftpanel.master.notifications.ThresholdChannelRouter
import io.craftpanel.master.service.repo.impl.AlertThresholdChannelRepositoryImpl
import io.craftpanel.master.service.repo.impl.NetworkRepositoryImpl
import io.craftpanel.master.service.repo.impl.NodeRepositoryImpl
import io.craftpanel.master.service.repo.impl.NotificationChannelRepositoryImpl
import io.craftpanel.master.service.repo.impl.ServerRepositoryImpl
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.call.*
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

class NotificationChannelsRoutesTest :
    FunSpec({

        beforeTest {
            TestDatabase.initIfNeeded()
            TestDatabase.reset()
        }

        val jwtManager = JwtManager(
            JwtConfig(
                secret = "test-secret-that-is-at-least-32-characters!!",
                issuer = "craftpanel-test",
                audience = "craftpanel-test",
                expirySeconds = 900
            )
        )

        fun tokenFor(userId: Uuid): String = jwtManager.generate(
            TokenClaims(userId = userId, name = "user", email = "user@example.com", groups = emptyList())
        )

        fun Route.configureChannelTest() {
            val cipher = SecretCipher(ByteArray(32) { 4 })
            val httpClient = HttpClient(MockEngine) {
                engine {
                    addHandler { respond("", HttpStatusCode.NoContent) }
                }
            }
            val sender = NotificationChannelSender(cipher, Json { encodeDefaults = true }, httpClient, retryDelaysMs = emptyList())
            val channelRepository = NotificationChannelRepositoryImpl()
            val accessResolver = testAccessResolver()
            val service = NotificationChannelService(
                channelRepository = channelRepository,
                networkRepository = NetworkRepositoryImpl(),
                serverRepository = ServerRepositoryImpl(),
                nodeRepository = NodeRepositoryImpl(),
                cipher = cipher,
                router = ThresholdChannelRouter(AlertThresholdChannelRepositoryImpl(), channelRepository, sender),
                channelAccessResolver = NotificationChannelAccessResolver(accessResolver),
                alertAccessResolver = AlertAccessResolver(accessResolver)
            )
            notificationChannelRoutes(service)
        }

        fun createUser(email: String): Uuid = transaction {
            Users.insert {
                it[Users.username] = email.substringBefore('@')
                it[Users.email] = email
                it[Users.passwordHash] = "hash"
                it[Users.isActive] = true
            }[Users.id].value
        }

        fun assignGroup(userId: Uuid, groupName: String, scopeType: String = "GLOBAL", scopeId: Uuid? = null) = transaction {
            val groupId = Groups.selectAll()
                .where { Groups.name eq groupName }
                .first()[Groups.id]
            UserGroupAssignments.insert {
                it[UserGroupAssignments.userId] = userId
                it[UserGroupAssignments.groupId] = groupId
                it[UserGroupAssignments.scopeType] = scopeType
                it[UserGroupAssignments.scopeId] = scopeId
            }
        }

        fun createNetwork(name: String): Uuid = transaction {
            ServerNetworks.insert { it[ServerNetworks.name] = name }[ServerNetworks.id].value
        }

        fun createDiscordBody(networkId: Uuid, name: String = "Discord") =
            """{"type":"DISCORD","name":"$name","secret":"https://discord.com/api/webhooks/42/token-value","scopes":[{"type":"NETWORK","id":"$networkId"}]}"""

        test("creating a channel requires server.notifications") {
            testApplication {
                testApp { _ -> configureChannelTest() }
                val client = jsonClient()
                val userId = createUser("operator@example.com")
                assignGroup(userId, "Operator")
                val networkId = createNetwork("net")
                val res = client.post("/api/notification-channels") {
                    header("Authorization", "Bearer ${tokenFor(userId)}")
                    contentType(ContentType.Application.Json)
                    setBody(createDiscordBody(networkId))
                }
                res.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("create returns scopes and never the webhook secret") {
            testApplication {
                testApp { _ -> configureChannelTest() }
                val client = jsonClient()
                val userId = createUser("admin@example.com")
                assignGroup(userId, "Server Admin")
                val networkId = createNetwork("net")
                val res = client.post("/api/notification-channels") {
                    header("Authorization", "Bearer ${tokenFor(userId)}")
                    contentType(ContentType.Application.Json)
                    setBody(createDiscordBody(networkId))
                }
                res.status shouldBe HttpStatusCode.Created
                res.bodyAsText() shouldNotContain "token-value"
                val body = res.body<JsonObject>()
                body["url"]!!.jsonPrimitive.content shouldBe "https://discord.com"
                body["has_secret"]!!.jsonPrimitive.boolean shouldBe true
                val scopes = body["scopes"] as JsonArray
                scopes.size shouldBe 1
                scopes[0].jsonObject["type"]!!.jsonPrimitive.content shouldBe "NETWORK"
                scopes[0].jsonObject["id"]!!.jsonPrimitive.content shouldBe networkId.toString()
            }
        }

        test("test endpoint reports success and list omits secrets") {
            testApplication {
                testApp { _ -> configureChannelTest() }
                val client = jsonClient()
                val userId = createUser("admin@example.com")
                assignGroup(userId, "Server Admin")
                val networkId = createNetwork("net")
                val token = tokenFor(userId)
                val created = client.post("/api/notification-channels") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody(createDiscordBody(networkId))
                }.body<JsonObject>()
                val channelId = created["id"]!!.jsonPrimitive.content

                val testRes = client.post("/api/notification-channels/$channelId/test") {
                    header("Authorization", "Bearer $token")
                }
                testRes.status shouldBe HttpStatusCode.OK
                testRes.body<JsonObject>()["success"]!!.jsonPrimitive.boolean shouldBe true

                val list = client.get("/api/notification-channels") {
                    header("Authorization", "Bearer $token")
                }
                list.status shouldBe HttpStatusCode.OK
                list.bodyAsText() shouldNotContain "token-value"
                ((list.body<JsonObject>()["channels"] as JsonArray).size) shouldBe 1
            }
        }

        test("a network-scoped admin cannot manage another network's channel") {
            testApplication {
                testApp { _ -> configureChannelTest() }
                val client = jsonClient()
                val adminA = createUser("admin-a@example.com")
                val networkA = createNetwork("net-a")
                assignGroup(adminA, "Server Admin", "NETWORK", networkA)
                val adminB = createUser("admin-b@example.com")
                val networkB = createNetwork("net-b")
                assignGroup(adminB, "Server Admin", "NETWORK", networkB)
                val tokenA = tokenFor(adminA)
                val created = client.post("/api/notification-channels") {
                    header("Authorization", "Bearer $tokenA")
                    contentType(ContentType.Application.Json)
                    setBody(createDiscordBody(networkA))
                }.body<JsonObject>()
                val channelId = created["id"]!!.jsonPrimitive.content

                client.patch("/api/notification-channels/$channelId") {
                    header("Authorization", "Bearer ${tokenFor(adminB)}")
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"stolen"}""")
                }.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("delete removes the channel and its scopes") {
            testApplication {
                testApp { _ -> configureChannelTest() }
                val client = jsonClient()
                val userId = createUser("admin@example.com")
                assignGroup(userId, "Server Admin")
                val networkId = createNetwork("net")
                val token = tokenFor(userId)
                val created = client.post("/api/notification-channels") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody(createDiscordBody(networkId))
                }.body<JsonObject>()
                val channelId = created["id"]!!.jsonPrimitive.content

                client.delete("/api/notification-channels/$channelId") {
                    header("Authorization", "Bearer $token")
                }.status shouldBe HttpStatusCode.NoContent

                (
                    (
                        client.get("/api/notification-channels") { header("Authorization", "Bearer $token") }
                            .body<JsonObject>()["channels"] as JsonArray
                        ).size
                    ) shouldBe 0
            }
        }

        test("scopes endpoint returns only authorized scopes") {
            testApplication {
                testApp { _ -> configureChannelTest() }
                val client = jsonClient()
                val userId = createUser("network-admin@example.com")
                val network = createNetwork("net")
                assignGroup(userId, "Server Admin", "NETWORK", network)

                val res = client.get("/api/notification-channels/scopes") {
                    header("Authorization", "Bearer ${tokenFor(userId)}")
                }
                res.status shouldBe HttpStatusCode.OK
                val body = res.body<JsonObject>()
                body["all_servers"]!!.jsonPrimitive.boolean shouldBe false
                (body["networks"] as JsonArray).size shouldBe 1
                body["all_nodes"]!!.jsonPrimitive.boolean shouldBe false
            }
        }
    })
