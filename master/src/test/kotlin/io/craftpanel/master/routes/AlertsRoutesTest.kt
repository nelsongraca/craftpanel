package io.craftpanel.master.routes

import io.craftpanel.master.*
import io.craftpanel.master.auth.*
import io.craftpanel.master.config.JwtConfig
import io.craftpanel.master.database.schema.*
import io.craftpanel.master.service.AlertService
import io.craftpanel.master.service.repo.impl.AlertRepositoryImpl
import io.craftpanel.master.service.repo.impl.AlertThresholdChannelRepositoryImpl
import io.craftpanel.master.service.repo.impl.NodeRepositoryImpl
import io.craftpanel.master.service.repo.impl.NotificationChannelRepositoryImpl
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.ktor.client.call.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.time.Clock
import kotlin.uuid.Uuid

class AlertsRoutesTest :
    FunSpec({
        val jwtConfig = JwtConfig(
            secret = "test-secret-that-is-at-least-32-characters!!",
            issuer = "craftpanel-test",
            audience = "craftpanel-test",
            expirySeconds = 900
        )
        val jwtManager = JwtManager(jwtConfig)

        beforeTest {
            TestDatabase.initIfNeeded()
            TestDatabase.reset()
        }

        fun Route.configureAlertsTest() {
            val repos = TestRepositories()
            val accessResolver = testAccessResolver()
            alertsRoutes(
                AlertService(
                    AlertRepositoryImpl(),
                    NodeRepositoryImpl(),
                    repos.serverRepository,
                    NotificationChannelRepositoryImpl(),
                    AlertThresholdChannelRepositoryImpl(),
                    accessResolver,
                    NotificationChannelAccessResolver(accessResolver)
                )
            )
        }

        fun createUser(email: String = "admin@example.com"): Uuid = transaction {
            Users.insert {
                it[Users.username] = email.substringBefore("@")
                it[Users.email] = email
                it[Users.passwordHash] = Argon2Hasher.hash("hunter2")
                it[Users.isActive] = true
            }[Users.id].let { Uuid.parse(it.toString()) }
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

        fun assignGlobalGroup(userId: Uuid, groupName: String) = assignGroup(userId, groupName)

        fun assignCustomGroup(userId: Uuid, permission: String, scopeType: String = "GLOBAL", scopeId: Uuid? = null) {
            val groupId = transaction {
                val id = Groups.insert {
                    it[Groups.name] = "custom-${Uuid.random()}"
                    it[Groups.isSystem] = false
                }[Groups.id]
                GroupPermissions.insert {
                    it[GroupPermissions.groupId] = id
                    it[GroupPermissions.permission] = permission
                }
                id
            }
            transaction {
                UserGroupAssignments.insert {
                    it[UserGroupAssignments.userId] = userId
                    it[UserGroupAssignments.groupId] = groupId
                    it[UserGroupAssignments.scopeType] = scopeType
                    it[UserGroupAssignments.scopeId] = scopeId
                }
            }
        }

        fun tokenFor(userId: Uuid): String = jwtManager.generate(TokenClaims(userId = userId, name = "admin", email = "admin@example.com", groups = emptyList()))

        fun createNode(hostname: String = "node-1"): Uuid = transaction {
            Nodes.insert {
                it[Nodes.hostname] = hostname
                it[Nodes.displayName] = hostname
                it[Nodes.publicIp] = "1.2.3.4"
                it[Nodes.privateIp] = "10.0.0.1"
                it[Nodes.tokenHash] = "a".repeat(64)
                it[Nodes.status] = "ACTIVE"
                it[Nodes.totalRamMb] = 8192
                it[Nodes.totalCpuMillicores] = 1024
            }[Nodes.id].let { Uuid.parse(it.toString()) }
        }

        fun createNetwork(name: String): Uuid = transaction {
            ServerNetworks.insert { it[ServerNetworks.name] = name }[ServerNetworks.id].value
        }

        fun createServer(nodeId: Uuid, networkId: Uuid?, name: String = "srv-${Uuid.random()}"): Uuid = transaction {
            Servers.insert {
                it[Servers.nodeId] = nodeId
                it[Servers.networkId] = networkId
                it[Servers.name] = name
                it[Servers.displayName] = name
                it[Servers.hostPort] = 25565
                it[Servers.memoryMb] = 1024
            }[Servers.id].value
        }

        fun createThresholdRow(scopeType: String, scopeId: Uuid): Uuid = transaction {
            AlertThresholds.insert {
                it[AlertThresholds.scopeType] = scopeType
                it[AlertThresholds.scopeId] = scopeId
                it[AlertThresholds.metric] = "cpu_percent"
                it[AlertThresholds.thresholdValue] = 80.0
            }[AlertThresholds.id].value
        }

        fun createEventRow(thresholdId: Uuid, message: String) = transaction {
            AlertEvents.insert {
                it[AlertEvents.thresholdId] = EntityID(thresholdId, AlertThresholds)
                it[AlertEvents.message] = message
            }
        }

        fun createChannel(name: String, scopeType: String, scopeId: Uuid?): Uuid = transaction {
            val id = NotificationChannels.insert {
                it[NotificationChannels.type] = "GENERIC"
                it[NotificationChannels.name] = name
                it[NotificationChannels.url] = "https://example.test/hook"
            }[NotificationChannels.id].value
            NotificationChannelScopes.insert {
                it[NotificationChannelScopes.channelId] = EntityID(id, NotificationChannels)
                it[NotificationChannelScopes.scopeType] = scopeType
                it[NotificationChannelScopes.scopeId] = scopeId
            }
            id
        }

        fun JsonObject.thresholdIds(): List<String> = (this["thresholds"] as JsonArray).map {
            it.jsonObject["id"]!!.jsonPrimitive.content
        }

        fun JsonObject.thresholds(): List<JsonObject> = (this["thresholds"] as JsonArray).map { it.jsonObject }

        fun JsonObject.eventMessages(): List<String> = (this["events"] as JsonArray).map {
            it.jsonObject["message"]!!.jsonPrimitive.content
        }

        fun JsonObject.serverNames(): List<String> = (this["servers"] as JsonArray).map {
            it.jsonObject["display_name"]!!.jsonPrimitive.content
        }

        fun JsonObject.nodeNames(): List<String> = (this["nodes"] as JsonArray).map {
            it.jsonObject["display_name"]!!.jsonPrimitive.content
        }

        // ── List thresholds ───────────────────────────────────────────────────────

        test("list thresholds requires alert permissions") {
            testApplication {
                testApp { _ -> configureAlertsTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Operator")
                val token = tokenFor(userId)
                val res = client.get("/api/alerts/thresholds") { header("Authorization", "Bearer $token") }
                res.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("list thresholds returns empty list when none exist") {
            testApplication {
                testApp { _ -> configureAlertsTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val token = tokenFor(userId)
                val res = client.get("/api/alerts/thresholds") { header("Authorization", "Bearer $token") }
                res.status shouldBe HttpStatusCode.OK
                val body = res.body<JsonObject>()
                body["thresholds"]!!.jsonArray.size shouldBe 0
            }
        }

        // ── Create threshold ──────────────────────────────────────────────────────

        test("create threshold with numeric value succeeds") {
            testApplication {
                testApp { _ -> configureAlertsTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val token = tokenFor(userId)
                val nodeId = createNode()

                val res = client.post("/api/alerts/thresholds") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"scope_type":"NODE","scope_id":"$nodeId","metric":"cpu_percent","threshold_value":80.0,"channel_ids":null}""")
                }
                res.status shouldBe HttpStatusCode.Created
                val body = res.body<JsonObject>()
                body["scope_type"]!!.jsonPrimitive.content shouldBe "NODE"
                body["metric"]!!.jsonPrimitive.content shouldBe "cpu_percent"
                body["threshold_value"]!!.jsonPrimitive.content.toDouble() shouldBe 80.0
            }
        }

        test("create threshold with state value succeeds") {
            testApplication {
                testApp { _ -> configureAlertsTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val token = tokenFor(userId)
                val nodeId = createNode()

                val res = client.post("/api/alerts/thresholds") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"scope_type":"NODE","scope_id":"$nodeId","metric":"server_health","threshold_state":"UNHEALTHY"}""")
                }
                res.status shouldBe HttpStatusCode.Created
                val body = res.body<JsonObject>()
                body["threshold_state"]!!.jsonPrimitive.content shouldBe "UNHEALTHY"
            }
        }

        test("create threshold rejects both value and state") {
            testApplication {
                testApp { _ -> configureAlertsTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val token = tokenFor(userId)
                val nodeId = createNode()

                val res = client.post("/api/alerts/thresholds") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"scope_type":"NODE","scope_id":"$nodeId","metric":"cpu_percent","threshold_value":80.0,"threshold_state":"UNHEALTHY"}""")
                }
                res.status shouldBe HttpStatusCode.UnprocessableEntity
            }
        }

        test("create threshold rejects neither value nor state") {
            testApplication {
                testApp { _ -> configureAlertsTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val token = tokenFor(userId)
                val nodeId = createNode()

                val res = client.post("/api/alerts/thresholds") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"scope_type":"NODE","scope_id":"$nodeId","metric":"cpu_percent"}""")
                }
                res.status shouldBe HttpStatusCode.UnprocessableEntity
            }
        }

        // ── Delete threshold ──────────────────────────────────────────────────────

        test("delete threshold removes it and its events") {
            testApplication {
                testApp { _ -> configureAlertsTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val token = tokenFor(userId)
                val nodeId = createNode()

                val thresholdId = transaction {
                    AlertThresholds.insert {
                        it[AlertThresholds.scopeType] = "NODE"
                        it[AlertThresholds.scopeId] = nodeId
                        it[AlertThresholds.metric] = "cpu_percent"
                        it[AlertThresholds.thresholdValue] = 90.0
                    }[AlertThresholds.id]
                }

                transaction {
                    AlertEvents.insert {
                        it[AlertEvents.thresholdId] = thresholdId
                        it[AlertEvents.message] = "test event"
                        it[AlertEvents.firedAt] = Clock.System.now()
                            .toLocalDateTime(TimeZone.UTC)
                    }
                }

                val res = client.delete("/api/alerts/thresholds/$thresholdId") {
                    header("Authorization", "Bearer $token")
                }
                res.status shouldBe HttpStatusCode.NoContent

                transaction {
                    AlertThresholds.selectAll()
                        .where { AlertThresholds.id eq thresholdId }
                        .count() shouldBe 0
                    AlertEvents.selectAll()
                        .where { AlertEvents.thresholdId eq thresholdId }
                        .count() shouldBe 0
                }
            }
        }

        test("delete nonexistent threshold returns 404") {
            testApplication {
                testApp { _ -> configureAlertsTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val token = tokenFor(userId)

                val res = client.delete("/api/alerts/thresholds/${Uuid.random()}") {
                    header("Authorization", "Bearer $token")
                }
                res.status shouldBe HttpStatusCode.NotFound
            }
        }

        // ── List events ───────────────────────────────────────────────────────────

        test("list events returns all events") {
            testApplication {
                testApp { _ -> configureAlertsTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val token = tokenFor(userId)
                val nodeId = createNode()
                val now = Clock.System.now()
                    .toLocalDateTime(TimeZone.UTC)

                val thresholdId = transaction {
                    AlertThresholds.insert {
                        it[AlertThresholds.scopeType] = "NODE"
                        it[AlertThresholds.scopeId] = nodeId
                        it[AlertThresholds.metric] = "ram_percent"
                        it[AlertThresholds.thresholdValue] = 85.0
                    }[AlertThresholds.id]
                }

                transaction {
                    AlertEvents.insert {
                        it[AlertEvents.thresholdId] = thresholdId
                        it[AlertEvents.message] = "Node node-1: ram_percent at 90.0%"
                        it[AlertEvents.firedAt] = now
                        it[AlertEvents.resolvedAt] = now
                    }
                    AlertEvents.insert {
                        it[AlertEvents.thresholdId] = thresholdId
                        it[AlertEvents.message] = "Node node-1: ram_percent at 88.0%"
                        it[AlertEvents.firedAt] = now
                    }
                }

                val res = client.get("/api/alerts/events") { header("Authorization", "Bearer $token") }
                res.status shouldBe HttpStatusCode.OK
                val events = res.body<JsonObject>()["events"]!!.jsonArray
                events.size shouldBe 2
            }
        }

        test("list events active_only filters resolved events") {
            testApplication {
                testApp { _ -> configureAlertsTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val token = tokenFor(userId)
                val nodeId = createNode()
                val now = Clock.System.now()
                    .toLocalDateTime(TimeZone.UTC)

                val thresholdId = transaction {
                    AlertThresholds.insert {
                        it[AlertThresholds.scopeType] = "NODE"
                        it[AlertThresholds.scopeId] = nodeId
                        it[AlertThresholds.metric] = "cpu_percent"
                        it[AlertThresholds.thresholdValue] = 80.0
                    }[AlertThresholds.id]
                }

                transaction {
                    AlertEvents.insert {
                        it[AlertEvents.thresholdId] = thresholdId
                        it[AlertEvents.message] = "resolved"
                        it[AlertEvents.firedAt] = now
                        it[AlertEvents.resolvedAt] = now
                    }
                    AlertEvents.insert {
                        it[AlertEvents.thresholdId] = thresholdId
                        it[AlertEvents.message] = "open"
                        it[AlertEvents.firedAt] = now
                    }
                }

                val res = client.get("/api/alerts/events?active_only=true") { header("Authorization", "Bearer $token") }
                res.status shouldBe HttpStatusCode.OK
                val events = res.body<JsonObject>()["events"]!!.jsonArray
                events.size shouldBe 1
                events[0].jsonObject["message"]!!.jsonPrimitive.content shouldBe "open"
            }
        }

        // ── Scope-aware permissions ───────────────────────────────────────────────

        test("network-scoped server.alerts sees only servers in that network") {
            testApplication {
                testApp { _ -> configureAlertsTest() }
                val client = jsonClient()
                val networkA = createNetwork("net-a")
                val networkB = createNetwork("net-b")
                val node = createNode()
                val serverA = createServer(node, networkA, "alpha")
                val serverB = createServer(node, networkB, "beta")
                val thresholdA = createThresholdRow("SERVER", serverA)
                val thresholdB = createThresholdRow("SERVER", serverB)
                val nodeThreshold = createThresholdRow("NODE", node)
                createEventRow(thresholdA, "event-a")
                createEventRow(thresholdB, "event-b")
                createEventRow(nodeThreshold, "event-node")

                val userId = createUser("network-admin@example.com")
                assignGroup(userId, "Server Admin", "NETWORK", networkA)
                val token = tokenFor(userId)

                val list = client.get("/api/alerts/thresholds") { header("Authorization", "Bearer $token") }
                list.status shouldBe HttpStatusCode.OK
                val body = list.body<JsonObject>()
                body.thresholdIds() shouldContainExactlyInAnyOrder listOf(thresholdA.toString())
                body.thresholds().single()["scope_name"]!!.jsonPrimitive.content shouldBe "alpha"
                body.thresholds().single()["can_manage"]!!.jsonPrimitive.boolean shouldBe true

                val events = client.get("/api/alerts/events") { header("Authorization", "Bearer $token") }
                events.status shouldBe HttpStatusCode.OK
                events.body<JsonObject>().eventMessages() shouldContainExactlyInAnyOrder listOf("event-a")

                val scopes = client.get("/api/alerts/scopes") { header("Authorization", "Bearer $token") }
                scopes.status shouldBe HttpStatusCode.OK
                val scopeBody = scopes.body<JsonObject>()
                scopeBody.serverNames() shouldContainExactlyInAnyOrder listOf("alpha")
                scopeBody.nodeNames() shouldBe emptyList()
            }
        }

        test("server-scoped server.alerts can only manage that server") {
            testApplication {
                testApp { _ -> configureAlertsTest() }
                val client = jsonClient()
                val node = createNode()
                val network = createNetwork("net")
                val serverA = createServer(node, network, "alpha")
                val serverB = createServer(node, network, "beta")
                val thresholdA = createThresholdRow("SERVER", serverA)
                createThresholdRow("SERVER", serverB)

                val userId = createUser("server-admin@example.com")
                assignGroup(userId, "Server Admin", "SERVER", serverA)
                val token = tokenFor(userId)

                val list = client.get("/api/alerts/thresholds") { header("Authorization", "Bearer $token") }
                list.body<JsonObject>().thresholdIds() shouldContainExactlyInAnyOrder listOf(thresholdA.toString())

                val denied = client.post("/api/alerts/thresholds") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"scope_type":"SERVER","scope_id":"$serverB","metric":"ram_percent","threshold_value":80.0}""")
                }
                denied.status shouldBe HttpStatusCode.Forbidden

                val allowed = client.post("/api/alerts/thresholds") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"scope_type":"SERVER","scope_id":"$serverA","metric":"ram_percent","threshold_value":80.0}""")
                }
                allowed.status shouldBe HttpStatusCode.Created

                client.delete("/api/alerts/thresholds/$thresholdA") { header("Authorization", "Bearer $token") }
                    .status shouldBe HttpStatusCode.NoContent
            }
        }

        test("global server.alerts sees every server but no node thresholds") {
            testApplication {
                testApp { _ -> configureAlertsTest() }
                val client = jsonClient()
                val node = createNode()
                val serverA = createServer(node, null, "alpha")
                val serverB = createServer(node, null, "beta")
                val thresholdA = createThresholdRow("SERVER", serverA)
                val thresholdB = createThresholdRow("SERVER", serverB)
                createThresholdRow("NODE", node)

                val userId = createUser("global-admin@example.com")
                assignGlobalGroup(userId, "Server Admin")
                val token = tokenFor(userId)

                val list = client.get("/api/alerts/thresholds") { header("Authorization", "Bearer $token") }
                list.body<JsonObject>().thresholdIds() shouldContainExactlyInAnyOrder listOf(thresholdA.toString(), thresholdB.toString())

                val denied = client.post("/api/alerts/thresholds") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"scope_type":"NODE","scope_id":"$node","metric":"ram_percent","threshold_value":80.0}""")
                }
                denied.status shouldBe HttpStatusCode.Forbidden

                val scopes = client.get("/api/alerts/scopes") { header("Authorization", "Bearer $token") }
                scopes.body<JsonObject>().nodeNames() shouldBe emptyList()
            }
        }

        test("node.alerts sees and manages only node thresholds") {
            testApplication {
                testApp { _ -> configureAlertsTest() }
                val client = jsonClient()
                val node = createNode("node-alpha")
                val server = createServer(node, null, "alpha")
                val nodeThreshold = createThresholdRow("NODE", node)
                val serverThreshold = createThresholdRow("SERVER", server)

                val userId = createUser("node-alert-admin@example.com")
                assignCustomGroup(userId, "node.alerts")
                val token = tokenFor(userId)

                val list = client.get("/api/alerts/thresholds") { header("Authorization", "Bearer $token") }
                list.status shouldBe HttpStatusCode.OK
                list.body<JsonObject>().thresholdIds() shouldContainExactlyInAnyOrder listOf(nodeThreshold.toString())

                val createNodeThreshold = client.post("/api/alerts/thresholds") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"scope_type":"NODE","scope_id":"$node","metric":"ram_percent","threshold_value":80.0}""")
                }
                createNodeThreshold.status shouldBe HttpStatusCode.Created

                val createServerThreshold = client.post("/api/alerts/thresholds") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"scope_type":"SERVER","scope_id":"$server","metric":"ram_percent","threshold_value":80.0}""")
                }
                createServerThreshold.status shouldBe HttpStatusCode.Forbidden

                client.delete("/api/alerts/thresholds/$serverThreshold") { header("Authorization", "Bearer $token") }
                    .status shouldBe HttpStatusCode.Forbidden

                val scopes = client.get("/api/alerts/scopes") { header("Authorization", "Bearer $token") }
                scopes.body<JsonObject>().nodeNames() shouldContainExactlyInAnyOrder listOf("node-alpha")
                scopes.body<JsonObject>().serverNames() shouldBe emptyList()
            }
        }

        test("thresholds attach direct notification channels") {
            testApplication {
                testApp { _ -> configureAlertsTest() }
                val client = jsonClient()
                val userId = createUser("channels@example.com")
                assignGlobalGroup(userId, "Server Admin")
                val node = createNode()
                val network = createNetwork("net")
                val serverA = createServer(node, network, "alpha")
                val serverB = createServer(node, network, "beta")
                val channelA = createChannel("ops", "SERVER", serverA)
                val channelB = createChannel("other", "SERVER", serverB)
                val token = tokenFor(userId)

                val created = client.post("/api/alerts/thresholds") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody(
                        """{"scope_type":"SERVER","scope_id":"$serverA","metric":"cpu_percent","threshold_value":80.0,"channel_ids":["$channelA"]}"""
                    )
                }
                created.status shouldBe HttpStatusCode.Created
                val body = created.body<JsonObject>()
                (body["channels"] as JsonArray).single().jsonObject["name"]!!.jsonPrimitive.content shouldBe "ops"
                val thresholdId = body["id"]!!.jsonPrimitive.content

                val list = client.get("/api/alerts/thresholds") { header("Authorization", "Bearer $token") }
                val listed = (list.body<JsonObject>()["thresholds"] as JsonArray).first().jsonObject
                (listed["channels"] as JsonArray).single().jsonObject["id"]!!.jsonPrimitive.content shouldBe channelA.toString()

                client.patch("/api/alerts/thresholds/$thresholdId/channels") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"channel_ids":["$channelB"]}""")
                }.status shouldBe HttpStatusCode.UnprocessableEntity

                val cleared = client.patch("/api/alerts/thresholds/$thresholdId/channels") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"channel_ids":[]}""")
                }
                cleared.status shouldBe HttpStatusCode.OK
                (cleared.body<JsonObject>()["channels"] as JsonArray).size shouldBe 0
            }
        }

        test("attaching a channel the caller cannot manage is forbidden") {
            testApplication {
                testApp { _ -> configureAlertsTest() }
                val client = jsonClient()
                val channelOwner = createUser("channel-owner@example.com")
                assignGlobalGroup(channelOwner, "Server Admin")
                val node = createNode()
                val server = createServer(node, null, "alpha")
                val channel = createChannel("global-hook", "ALL_SERVERS", null)
                val thresholdId = createThresholdRow("SERVER", server)

                val alertOnly = createUser("alert-only@example.com")
                assignCustomGroup(alertOnly, "server.alerts")
                val token = tokenFor(alertOnly)

                val create = client.post("/api/alerts/thresholds") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody(
                        """{"scope_type":"SERVER","scope_id":"$server","metric":"cpu_percent","threshold_value":80.0,"channel_ids":["$channel"]}"""
                    )
                }
                create.status shouldBe HttpStatusCode.Forbidden

                val patchChannels = client.patch("/api/alerts/thresholds/$thresholdId/channels") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"channel_ids":["$channel"]}""")
                }
                patchChannels.status shouldBe HttpStatusCode.Forbidden

                val patchThreshold = client.patch("/api/alerts/thresholds/$thresholdId") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"metric":"cpu_percent","threshold_value":90.0,"channel_ids":["$channel"]}""")
                }
                patchThreshold.status shouldBe HttpStatusCode.Forbidden
            }
        }

        // ── Update threshold ─────────────────────────────────────────────────────

        test("update threshold changes metric, trigger, and channels") {
            testApplication {
                testApp { _ -> configureAlertsTest() }
                val client = jsonClient()
                val userId = createUser("update@example.com")
                assignGlobalGroup(userId, "Super Admin")
                val node = createNode()
                val channel = createChannel("ops", "NODE", node)
                val thresholdId = createThresholdRow("NODE", node)
                val token = tokenFor(userId)

                val res = client.patch("/api/alerts/thresholds/$thresholdId") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"metric":"ram_percent","threshold_value":92.5,"channel_ids":["$channel"]}""")
                }
                res.status shouldBe HttpStatusCode.OK
                val body = res.body<JsonObject>()
                body["metric"]!!.jsonPrimitive.content shouldBe "ram_percent"
                body["threshold_value"]!!.jsonPrimitive.content.toDouble() shouldBe 92.5
                (body["channels"] as JsonArray).single().jsonObject["name"]!!.jsonPrimitive.content shouldBe "ops"

                val preserved = client.patch("/api/alerts/thresholds/$thresholdId") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"metric":"ram_percent","threshold_value":95.0}""")
                }
                preserved.status shouldBe HttpStatusCode.OK
                (preserved.body<JsonObject>()["channels"] as JsonArray).single().jsonObject["id"]!!.jsonPrimitive.content shouldBe channel.toString()

                val cleared = client.patch("/api/alerts/thresholds/$thresholdId") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"metric":"ram_percent","threshold_value":95.0,"channel_ids":[]}""")
                }
                cleared.status shouldBe HttpStatusCode.OK
                (cleared.body<JsonObject>()["channels"] as JsonArray).size shouldBe 0
            }
        }

        test("update threshold can switch between numeric and state triggers") {
            testApplication {
                testApp { _ -> configureAlertsTest() }
                val client = jsonClient()
                val userId = createUser("switch@example.com")
                assignGlobalGroup(userId, "Super Admin")
                val node = createNode()
                val server = createServer(node, null, "alpha")
                val thresholdId = createThresholdRow("SERVER", server)
                val token = tokenFor(userId)

                val stateRes = client.patch("/api/alerts/thresholds/$thresholdId") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"metric":"server_health","threshold_state":"UNHEALTHY"}""")
                }
                stateRes.status shouldBe HttpStatusCode.OK
                val stateBody = stateRes.body<JsonObject>()
                stateBody["threshold_state"]!!.jsonPrimitive.content shouldBe "UNHEALTHY"
                (stateBody["threshold_value"] == null || stateBody["threshold_value"] is JsonNull) shouldBe true

                val numericRes = client.patch("/api/alerts/thresholds/$thresholdId") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"metric":"cpu_percent","threshold_value":70.0}""")
                }
                numericRes.status shouldBe HttpStatusCode.OK
                val numericBody = numericRes.body<JsonObject>()
                numericBody["metric"]!!.jsonPrimitive.content shouldBe "cpu_percent"
                numericBody["threshold_value"]!!.jsonPrimitive.content.toDouble() shouldBe 70.0
                (numericBody["threshold_state"] == null || numericBody["threshold_state"] is JsonNull) shouldBe true
            }
        }

        test("update threshold rejects invalid triggers") {
            testApplication {
                testApp { _ -> configureAlertsTest() }
                val client = jsonClient()
                val userId = createUser("invalid@example.com")
                assignGlobalGroup(userId, "Super Admin")
                val node = createNode()
                val thresholdId = createThresholdRow("NODE", node)
                val token = tokenFor(userId)

                client.patch("/api/alerts/thresholds/$thresholdId") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"metric":"cpu_percent"}""")
                }.status shouldBe HttpStatusCode.UnprocessableEntity

                client.patch("/api/alerts/thresholds/$thresholdId") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"metric":"cpu_percent","threshold_value":80.0,"threshold_state":"UNHEALTHY"}""")
                }.status shouldBe HttpStatusCode.UnprocessableEntity
            }
        }

        test("update threshold resolves open events when the trigger changes") {
            testApplication {
                testApp { _ -> configureAlertsTest() }
                val client = jsonClient()
                val userId = createUser("resolve@example.com")
                assignGlobalGroup(userId, "Super Admin")
                val node = createNode()
                val thresholdId = createThresholdRow("NODE", node)
                createEventRow(thresholdId, "open event")
                val token = tokenFor(userId)

                val res = client.patch("/api/alerts/thresholds/$thresholdId") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"metric":"ram_percent","threshold_value":85.0}""")
                }
                res.status shouldBe HttpStatusCode.OK

                transaction {
                    val open = AlertEvents.selectAll()
                        .where { AlertEvents.thresholdId eq thresholdId }
                        .single()
                    (open[AlertEvents.resolvedAt] != null) shouldBe true
                }
            }
        }

        test("update threshold enforces scoped permissions") {
            testApplication {
                testApp { _ -> configureAlertsTest() }
                val client = jsonClient()
                val node = createNode()
                val network = createNetwork("net")
                val serverA = createServer(node, network, "alpha")
                val serverB = createServer(node, network, "beta")
                val thresholdB = createThresholdRow("SERVER", serverB)

                val userId = createUser("scoped-update@example.com")
                assignGroup(userId, "Server Admin", "SERVER", serverA)
                val token = tokenFor(userId)

                client.patch("/api/alerts/thresholds/$thresholdB") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"metric":"ram_percent","threshold_value":85.0}""")
                }.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("users with no alert permission get 403 from scopes") {
            testApplication {
                testApp { _ -> configureAlertsTest() }
                val client = jsonClient()
                val userId = createUser("no-access@example.com")
                assignGlobalGroup(userId, "Operator")
                val token = tokenFor(userId)
                client.get("/api/alerts/scopes") { header("Authorization", "Bearer $token") }
                    .status shouldBe HttpStatusCode.Forbidden
            }
        }
    })
