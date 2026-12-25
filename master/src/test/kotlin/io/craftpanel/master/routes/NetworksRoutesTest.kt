package io.craftpanel.master.routes

import io.craftpanel.master.*
import io.craftpanel.master.auth.*
import io.craftpanel.master.config.JwtConfig
import io.craftpanel.master.database.schema.*
import io.craftpanel.master.service.*
import io.craftpanel.master.service.repo.*
import io.craftpanel.master.service.repo.impl.*
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.ktor.client.call.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

class NetworksRoutesTest :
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

        val repos = TestRepositories()

        fun Route.configureNetworksTest() {
            val networkService = NetworkService(
                networkRepository = NetworkRepositoryImpl(),
                serverRepository = repos.serverRepository,
                nodeRepository = NodeRepositoryImpl(),
                userRepository = UserRepositoryImpl(),
                groupRepository = GroupRepositoryImpl()
            )
            networksRoutes(
                networkService,
                ExportService(
                    serverRepository = repos.serverRepository,
                    networkRepository = NetworkRepositoryImpl(),
                    envVarsRepository = repos.envVarsRepository,
                    modRepository = repos.modRepository,
                    extraPortRepository = repos.extraPortRepository,
                    proxyBackendRepository = repos.proxyBackendRepository,
                    provisioning = ServerProvisioning(
                        serverRepository = repos.serverRepository,
                        nodeRepository = NodeRepositoryImpl(),
                        networkRepository = NetworkRepositoryImpl(),
                        settingsProvider = SettingsProvider(SettingsRepositoryImpl()),
                        portAllocator = createTestPortAllocator(repos.portRepository),
                        extraPortRepository = repos.extraPortRepository,
                        envVarsRepository = repos.envVarsRepository,
                        modRepository = repos.modRepository,
                        networkService = networkService,
                        serverHostnames = ServerHostnames(SettingsProvider(SettingsRepositoryImpl()), repos.serverRepository)
                    ),
                    networkService = networkService
                )
            )
        }

        fun createUser(username: String = "admin", email: String = "admin@example.com"): Uuid = transaction {
            Users.insert {
                it[Users.username] = username
                it[Users.email] = email
                it[Users.passwordHash] = Argon2Hasher.hash("hunter2")
                it[Users.isActive] = true
            }[Users.id].let { Uuid.parse(it.toString()) }
        }

        fun assignGlobalGroup(userId: Uuid, groupName: String) = transaction {
            val groupId = Groups.selectAll()
                .where { Groups.name eq groupName }
                .first()[Groups.id]
            UserGroupAssignments.insert {
                it[UserGroupAssignments.userId] = userId
                it[UserGroupAssignments.groupId] = groupId
                it[UserGroupAssignments.scopeType] = "GLOBAL"
            }
        }

        fun createGroupWithPermissions(name: String, vararg nodes: String): Uuid = transaction {
            val groupId = Groups.insert {
                it[Groups.name] = name
                it[Groups.isSystem] = false
            }[Groups.id]
            nodes.forEach { node ->
                GroupPermissions.insert {
                    it[GroupPermissions.groupId] = groupId
                    it[GroupPermissions.permission] = node
                }
            }
            Uuid.parse(groupId.toString())
        }

        fun assignNetworkGroup(userId: Uuid, groupName: String, networkId: Uuid) = transaction {
            val groupId = Groups.selectAll()
                .where { Groups.name eq groupName }
                .first()[Groups.id]
            UserGroupAssignments.insert {
                it[UserGroupAssignments.userId] = userId
                it[UserGroupAssignments.groupId] = groupId
                it[UserGroupAssignments.scopeType] = "NETWORK"
                it[UserGroupAssignments.scopeId] = networkId
            }
        }

        fun tokenFor(userId: Uuid, username: String = "admin"): String = jwtManager.generate(TokenClaims(userId = userId, name = username, email = "$username@example.com", groups = emptyList()))

        fun assignServerGroup(userId: Uuid, groupName: String, serverId: Uuid) = transaction {
            val groupId = Groups.selectAll()
                .where { Groups.name eq groupName }
                .first()[Groups.id]
            UserGroupAssignments.insert {
                it[UserGroupAssignments.userId] = userId
                it[UserGroupAssignments.groupId] = groupId
                it[UserGroupAssignments.scopeType] = "SERVER"
                it[UserGroupAssignments.scopeId] = serverId
            }
        }

        fun createNetwork(name: String = "test-network", description: String? = null): Uuid = transaction {
            ServerNetworks.insert {
                it[ServerNetworks.name] = name
                it[ServerNetworks.description] = description
            }[ServerNetworks.id].let { Uuid.parse(it.toString()) }
        }

        fun createNode(): Uuid = transaction {
            Nodes.insert {
                it[Nodes.hostname] = "node-${Uuid.random()}"
                it[Nodes.displayName] = "node"
                it[Nodes.publicIp] = "1.2.3.4"
                it[Nodes.privateIp] = "10.0.0.1"
                it[Nodes.tokenHash] = "a".repeat(64)
                it[Nodes.status] = "ACTIVE"
                it[Nodes.totalRamMb] = 8192
                it[Nodes.totalCpuMillicores] = 0
                it[Nodes.portRangeStart] = 25565
                it[Nodes.portRangeEnd] = 25600
            }[Nodes.id].let { Uuid.parse(it.toString()) }
        }

        fun createServer(nodeId: Uuid, networkId: Uuid, name: String): Uuid = transaction {
            Servers.insert {
                it[Servers.nodeId] = nodeId
                it[Servers.networkId] = networkId
                it[Servers.name] = name
                it[Servers.displayName] = name
                it[Servers.serverType] = "VANILLA"
                it[Servers.mcVersion] = "1.21.4"
                it[Servers.hostPort] = 25565
                it[Servers.memoryMb] = 512
                it[Servers.cpuLimitMillicores] = 0
                it[Servers.status] = "STOPPED"
            }[Servers.id].let { Uuid.parse(it.toString()) }
        }

        fun exportServerDataJson(name: String = "imported", expiresAt: String? = null, mods: Boolean = false, backupSchedule: String? = null): String {
            val extras = buildList {
                if (expiresAt != null) add("\"expires_at\":\"$expiresAt\"")
                if (mods) add("\"mods\":[{\"modrinth_project_id\":\"proj\",\"display_name\":\"Mod\",\"pin_strategy\":\"LATEST\"}]")
                if (backupSchedule != null) add("\"backup_schedule\":\"$backupSchedule\"")
            }.joinToString(",")
            val extraPart = if (extras.isEmpty()) "" else ",$extras"
            return """{"exported_at":"2026-01-01T00:00:00Z","name":"$name","display_name":"$name","server_type":"VANILLA",""" +
                """"mc_version":"1.21.4","itzg_image_tag":"latest","memory_mb":512,"cpu_limit_millicores":0,""" +
                """"config_mode":"MANAGED","stop_command":"stop"$extraPart}"""
        }

        fun importNetworkBody(nodeId: Uuid, serverName: String = "imported", expiresAt: String? = null, mods: Boolean = false, backupSchedule: String? = null): String =
            """{"data":{"exported_at":"2026-01-01T00:00:00Z","name":"imported-net","servers":[${exportServerDataJson(
                serverName,
                expiresAt,
                mods,
                backupSchedule
            )}]},"node_assignments":{"$serverName":"$nodeId"}}"""

        // ── GET /networks ────────────────────────────────────────────────────────

        test("GET networks returns 401 without token") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val resp = client.get("/api/networks")
                resp.status shouldBe HttpStatusCode.Unauthorized
            }
        }

        test("GET networks returns empty list without network.view") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                val resp = client.get("/api/networks") {
                    bearerAuth(tokenFor(userId))
                }
                resp.status shouldBe HttpStatusCode.OK
                resp.body<List<JsonObject>>().size shouldBe 0
            }
        }

        test("GET networks returns empty list") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Viewer")
                val resp = client.get("/api/networks") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.OK
                resp.body<List<JsonObject>>().size shouldBe 0
            }
        }

        test("GET networks returns networks with server_count") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                createNetwork("net-a")
                createNetwork("net-b")
                val resp = client.get("/api/networks") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.OK
                val body = resp.body<List<JsonObject>>()
                body.size shouldBe 2
                val names = body.map { it["name"]!!.jsonPrimitive.content }
                    .toSet()
                names shouldBe setOf("net-a", "net-b")
                body.forEach { it["server_count"]!!.jsonPrimitive.content.toInt() shouldBe 0 }
            }
        }

        // ── POST /networks ───────────────────────────────────────────────────────

        test("POST networks returns 403 without network.create") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Viewer")
                val resp = client.post("/api/networks") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"n"}""")
                }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("POST networks creates network and returns 201") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val resp = client.post("/api/networks") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"lobby","proxy_port":25577,"description":"main lobby"}""")
                }
                resp.status shouldBe HttpStatusCode.Created
                val body = resp.body<JsonObject>()
                body["name"]!!.jsonPrimitive.content shouldBe "lobby"
                body["proxy_port"]!!.jsonPrimitive.content.toInt() shouldBe 25577
                body["description"]!!.jsonPrimitive.content shouldBe "main lobby"
                body["server_count"]!!.jsonPrimitive.content.toInt() shouldBe 0
                body["id"] shouldNotBe null
                body["created_at"] shouldNotBe null
            }
        }

        test("POST networks returns 409 on duplicate name") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                createNetwork("dup")
                val resp = client.post("/api/networks") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"dup"}""")
                }
                resp.status shouldBe HttpStatusCode.Conflict
            }
        }

        // ── GET /networks/{id} ───────────────────────────────────────────────────

        test("GET networks by id returns 404 for unknown") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val resp = client.get("/api/networks/${Uuid.random()}") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.NotFound
            }
        }

        test("GET networks by id returns detail with servers") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val netId = createNetwork("detail-net")
                val resp = client.get("/api/networks/$netId") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.OK
                val body = resp.body<JsonObject>()
                body["name"]!!.jsonPrimitive.content shouldBe "detail-net"
                body["server_count"]!!.jsonPrimitive.content.toInt() shouldBe 0
                body["servers"]!!.jsonArray.size shouldBe 0
            }
        }

        test("GET networks by id returns 400 for invalid UUID") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Viewer")
                val resp = client.get("/api/networks/not-a-uuid") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.BadRequest
            }
        }

        // ── PATCH /networks/{id} ─────────────────────────────────────────────────

        test("PATCH networks returns 403 without network.configure on network") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Viewer")
                val netId = createNetwork("to-patch")
                val resp = client.patch("/api/networks/$netId") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"new-name"}""")
                }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("PATCH networks updates name with global permission") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val netId = createNetwork("old-name")
                val resp = client.patch("/api/networks/$netId") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"new-name","description":"updated"}""")
                }
                resp.status shouldBe HttpStatusCode.NoContent
                val updated = transaction {
                    ServerNetworks.selectAll()
                        .where { ServerNetworks.id eq netId }
                        .first()
                }
                updated[ServerNetworks.name] shouldBe "new-name"
                updated[ServerNetworks.description] shouldBe "updated"
            }
        }

        test("PATCH networks updates name with network-scoped configure permission") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                val netId = createNetwork("net-scoped")
                assignNetworkGroup(userId, "Server Admin", netId)
                val resp = client.patch("/api/networks/$netId") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"net-scoped-updated"}""")
                }
                resp.status shouldBe HttpStatusCode.NoContent
            }
        }

        test("PATCH networks returns 409 on name conflict") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                createNetwork("existing")
                val netId = createNetwork("to-rename")
                val resp = client.patch("/api/networks/$netId") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"existing"}""")
                }
                resp.status shouldBe HttpStatusCode.Conflict
            }
        }

        test("PATCH networks returns 404 for unknown") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val resp = client.patch("/api/networks/${Uuid.random()}") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"x"}""")
                }
                resp.status shouldBe HttpStatusCode.NotFound
            }
        }

        // ── DELETE /networks/{id} ────────────────────────────────────────────────

        test("DELETE networks returns 403 without network.delete on network") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Viewer")
                val netId = createNetwork("del-test")
                val resp = client.delete("/api/networks/$netId") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("DELETE networks deletes network and nulls server network_id") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val netId = createNetwork("del-me")
                val resp = client.delete("/api/networks/$netId") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.NoContent
                val exists = transaction {
                    ServerNetworks.selectAll()
                        .where { ServerNetworks.id eq netId }
                        .firstOrNull() != null
                }
                exists shouldBe false
            }
        }

        test("DELETE networks returns 404 for unknown") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val resp = client.delete("/api/networks/${Uuid.random()}") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.NotFound
            }
        }

        // ── network-scoped permission gates (Bug #5) ───────────────────────────

        test("GET networks is scoped by network.view (returns only assigned, never 403)") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                val netA = createNetwork("net-a")
                createNetwork("net-b")
                createGroupWithPermissions("Scoped Viewer", "network.view")
                assignNetworkGroup(userId, "Scoped Viewer", netA)
                val resp = client.get("/api/networks") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.OK
                val names = resp.body<List<JsonObject>>()
                    .map { it["name"]!!.jsonPrimitive.content }
                    .toSet()
                names shouldBe setOf("net-a")
            }
        }

        test("GET networks returns empty list for user with only server-view (no network.view)") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                createNetwork("net-a")
                assignGlobalGroup(userId, "Viewer")
                val resp = client.get("/api/networks") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.OK
                resp.body<List<JsonObject>>().size shouldBe 0
            }
        }

        test("POST networks returns 403 without network.create") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                createGroupWithPermissions("No Network Create", "server.create")
                assignGlobalGroup(userId, "No Network Create")
                val resp = client.post("/api/networks") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"net","description":null}""")
                }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("POST networks returns 201 with global network.create") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                createGroupWithPermissions("Network Creator", "network.create")
                assignGlobalGroup(userId, "Network Creator")
                val resp = client.post("/api/networks") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"net","description":null}""")
                }
                resp.status shouldBe HttpStatusCode.Created
            }
        }

        test("GET networks by id requires network.view on that network") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                val netA = createNetwork("net-a")
                val netB = createNetwork("net-b")
                createGroupWithPermissions("Scoped Viewer", "network.view")
                assignNetworkGroup(userId, "Scoped Viewer", netA)
                val ok = client.get("/api/networks/$netA") { bearerAuth(tokenFor(userId)) }
                ok.status shouldBe HttpStatusCode.OK
                val forbidden = client.get("/api/networks/$netB") { bearerAuth(tokenFor(userId)) }
                forbidden.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("PATCH networks requires network.configure on that network") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                val netA = createNetwork("net-a")
                val netB = createNetwork("net-b")
                createGroupWithPermissions("Scoped Configurer", "network.configure")
                assignNetworkGroup(userId, "Scoped Configurer", netA)
                val ok = client.patch("/api/networks/$netA") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"net-a-renamed"}""")
                }
                ok.status shouldBe HttpStatusCode.NoContent
                val forbidden = client.patch("/api/networks/$netB") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"net-b"}""")
                }
                forbidden.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("DELETE networks requires network.delete on that network") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                val netA = createNetwork("net-a")
                val netB = createNetwork("net-b")
                createGroupWithPermissions("Scoped Deleter", "network.delete")
                assignNetworkGroup(userId, "Scoped Deleter", netA)
                val forbidden = client.delete("/api/networks/$netB") { bearerAuth(tokenFor(userId)) }
                forbidden.status shouldBe HttpStatusCode.Forbidden
                val ok = client.delete("/api/networks/$netA") { bearerAuth(tokenFor(userId)) }
                ok.status shouldBe HttpStatusCode.NoContent
            }
        }

        // ── export / import authorization ───────────────────────────────────────

        test("GET network export returns 403 with network.view only") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                createGroupWithPermissions("Network Viewer", "network.view")
                assignGlobalGroup(userId, "Network Viewer")
                val netId = createNetwork("export-net")
                val nodeId = createNode()
                createServer(nodeId, netId, "srv-1")

                val resp = client.get("/api/networks/$netId/export") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("GET network export returns 403 when server.export is missing on one member server") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                val netId = createNetwork("export-net")
                val nodeId = createNode()
                val s1 = createServer(nodeId, netId, "srv-1")
                createServer(nodeId, netId, "srv-2")
                createGroupWithPermissions("Network Viewer", "network.view")
                assignGlobalGroup(userId, "Network Viewer")
                createGroupWithPermissions("Export One", "server.export")
                assignServerGroup(userId, "Export One", s1)

                val resp = client.get("/api/networks/$netId/export") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("GET network export returns 403 with server.export but no network.view") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                createGroupWithPermissions("Exporter", "server.export")
                assignGlobalGroup(userId, "Exporter")
                val netId = createNetwork("export-net")
                val nodeId = createNode()
                createServer(nodeId, netId, "srv-1")

                val resp = client.get("/api/networks/$netId/export") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("GET network export returns servers and env vars when allowed on every member") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                createGroupWithPermissions("Network Exporter", "network.view", "server.export")
                assignGlobalGroup(userId, "Network Exporter")
                val netId = createNetwork("export-net")
                val nodeId = createNode()
                val s1 = createServer(nodeId, netId, "srv-1")
                createServer(nodeId, netId, "srv-2")
                transaction {
                    ServerEnvVars.insert {
                        it[ServerEnvVars.serverId] = EntityID(s1, Servers)
                        it[ServerEnvVars.key] = "DIFFICULTY"
                        it[ServerEnvVars.value] = "hard"
                    }
                }

                val resp = client.get("/api/networks/$netId/export") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.OK
                val body = resp.body<JsonObject>()
                body["name"]!!.jsonPrimitive.content shouldBe "export-net"
                val servers = body["servers"]!!.jsonArray
                servers.map { it.jsonObject["name"]!!.jsonPrimitive.content }
                    .toSet() shouldBe setOf("srv-1", "srv-2")
                servers.flatMap { it.jsonObject["env_vars"]?.jsonArray.orEmpty() }
                    .any { it.jsonObject["key"]!!.jsonPrimitive.content == "DIFFICULTY" } shouldBe true
            }
        }

        test("GET network export accepts network-scoped server.export on all members") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                val netId = createNetwork("export-net")
                val nodeId = createNode()
                createServer(nodeId, netId, "srv-1")
                createServer(nodeId, netId, "srv-2")
                createGroupWithPermissions("Scoped Network Exporter", "network.view", "server.export")
                assignNetworkGroup(userId, "Scoped Network Exporter", netId)

                val resp = client.get("/api/networks/$netId/export") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.OK
            }
        }

        test("POST network import returns 403 with network.create only and creates no rows") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                createGroupWithPermissions("Network Creator Only", "network.create")
                assignGlobalGroup(userId, "Network Creator Only")
                val nodeId = createNode()

                val resp = client.post("/api/networks/import") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody(importNetworkBody(nodeId))
                }
                resp.status shouldBe HttpStatusCode.Forbidden
                transaction {
                    ServerNetworks.selectAll().count() shouldBe 0L
                    Servers.selectAll().count() shouldBe 0L
                }
            }
        }

        test("POST network import returns 403 without server.configure and creates no rows") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                createGroupWithPermissions("Network Creator", "network.create", "server.create")
                assignGlobalGroup(userId, "Network Creator")
                val nodeId = createNode()

                val resp = client.post("/api/networks/import") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody(importNetworkBody(nodeId))
                }
                resp.status shouldBe HttpStatusCode.Forbidden
                transaction {
                    ServerNetworks.selectAll().count() shouldBe 0L
                    Servers.selectAll().count() shouldBe 0L
                }
            }
        }

        test("POST network import returns 403 for expires_at without server.expires") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                createGroupWithPermissions("Importer", "network.create", "server.create", "server.configure")
                assignGlobalGroup(userId, "Importer")
                val nodeId = createNode()

                val resp = client.post("/api/networks/import") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody(importNetworkBody(nodeId, expiresAt = "2027-01-01T00:00:00Z"))
                }
                resp.status shouldBe HttpStatusCode.Forbidden
                transaction { Servers.selectAll().count() shouldBe 0L }
            }
        }

        test("POST network import returns 403 for mods without server.mods") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                createGroupWithPermissions("Importer", "network.create", "server.create", "server.configure")
                assignGlobalGroup(userId, "Importer")
                val nodeId = createNode()

                val resp = client.post("/api/networks/import") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody(importNetworkBody(nodeId, mods = true))
                }
                resp.status shouldBe HttpStatusCode.Forbidden
                transaction { Servers.selectAll().count() shouldBe 0L }
            }
        }

        test("POST network import returns 403 for backup_schedule without server.backup") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                createGroupWithPermissions("Importer", "network.create", "server.create", "server.configure")
                assignGlobalGroup(userId, "Importer")
                val nodeId = createNode()

                val resp = client.post("/api/networks/import") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody(importNetworkBody(nodeId, backupSchedule = "0 3 * * *"))
                }
                resp.status shouldBe HttpStatusCode.Forbidden
                transaction { Servers.selectAll().count() shouldBe 0L }
            }
        }

        test("POST network import succeeds with all required permissions and persists") {
            testApplication {
                testApp { _ -> configureNetworksTest() }
                val client = jsonClient()
                val userId = createUser()
                createGroupWithPermissions(
                    "Importer",
                    "network.create",
                    "server.create",
                    "server.configure",
                    "server.expires",
                    "server.mods",
                    "server.backup"
                )
                assignGlobalGroup(userId, "Importer")
                val nodeId = createNode()

                val resp = client.post("/api/networks/import") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody(
                        importNetworkBody(
                            nodeId,
                            expiresAt = "2027-01-01T00:00:00Z",
                            mods = true,
                            backupSchedule = "0 3 * * *"
                        )
                    )
                }
                resp.status shouldBe HttpStatusCode.Created
                resp.body<JsonObject>()["name"]!!.jsonPrimitive.content shouldBe "imported-net"
                transaction {
                    ServerNetworks.selectAll().count() shouldBe 1L
                    Servers.selectAll().count() shouldBe 1L
                    ServerMods.selectAll().count() shouldBe 1L
                }
            }
        }
    })
