package io.craftpanel.master.routes

import io.craftpanel.master.*
import io.craftpanel.master.auth.*
import io.craftpanel.master.config.JwtConfig
import io.craftpanel.master.crypto.SecretCipher
import io.craftpanel.master.database.entity.Server
import io.craftpanel.master.database.schema.*
import io.craftpanel.master.dns.DnsProvider
import io.craftpanel.master.dns.DnsRecord
import io.craftpanel.master.service.*
import io.craftpanel.master.service.repo.*
import io.craftpanel.master.service.repo.impl.*
import io.craftpanel.proto.ServerDesiredState
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.ktor.client.call.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

private class FakeDnsProvider(private val existing: Map<String, String> = emptyMap(), private val failDelete: Boolean = false) : DnsProvider {
    val created = mutableListOf<Pair<String, String>>()
    val updated = mutableListOf<String>()
    val deleted = mutableListOf<String>()

    override val type = "test"

    override suspend fun createARecord(zoneId: String, hostname: String, ip: String, ttl: Int): String {
        created += hostname to ip
        return "rec-$hostname"
    }

    override suspend fun updateARecord(zoneId: String, recordId: String, ip: String, ttl: Int) {
        updated += recordId
    }

    override suspend fun deleteARecord(zoneId: String, recordId: String) {
        if (failDelete) throw BadGatewayException("DNS error: delete failed")
        deleted += recordId
    }

    override suspend fun findARecord(zoneId: String, hostname: String): DnsRecord? = existing[hostname]?.let { DnsRecord(it, hostname) }

    override suspend fun verifyZone(zoneId: String) {}
}

class ServersRoutesTest :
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

        lateinit var repos: TestRepositories

        fun Route.configureServersTest(gateway: TestAgentGateway = TestAgentGateway(), dnsProvider: DnsProvider? = null) {
            repos = TestRepositories()
            val serverRepository = repos.serverRepository
            val networkRepository = NetworkRepositoryImpl()
            val settingsRepository = SettingsRepositoryImpl()
            val nodeRepository = NodeRepositoryImpl()
            val serverHostnames = ServerHostnames(
                settingsProvider = SettingsProvider(settingsRepository),
                serverRepository = serverRepository
            )
            val specSync = testServerSpecSync(repos, gateway)
            val proxyPatchWriter = ProxyPatchWriter(
                patchService = ProxyConfigPatchService(repos.proxyBackendRepository, serverRepository),
                writeFile = { _, _, _ -> }
            )
            val cloneDataService = CloneDataService(
                cloneRepository = repos.cloneRepository,
                serverRepository = serverRepository,
                nodeRepository = nodeRepository,
                envVarsRepository = repos.envVarsRepository,
                portAllocator = createTestPortAllocator(repos.portRepository),
                gateway = gateway,
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            )
            val lifecycleService = ServerLifecycleService(
                serverRepository = serverRepository,
                serverIntent = ServerIntent(serverRepository),
                proxyPatchWriter = proxyPatchWriter,
                backendForwardingService = BackendForwardingService(
                    serverRepository = serverRepository,
                    proxyBackendRepository = repos.proxyBackendRepository,
                    envVarsRepository = repos.envVarsRepository,
                    cipher = SecretCipher(ByteArray(32) { 0x42 }),
                    writeFile = { _, _, _ -> },
                    specSync = specSync
                ),
                specSync = specSync,
                cloneDataService = cloneDataService
            )
            val exposureService = ServerExposureService(
                dnsProvider = { dnsProvider },
                specSync = specSync,
                serverRepository = serverRepository,
                nodeRepository = nodeRepository,
                serverHostnames = serverHostnames
            )
            val networkService = NetworkService(
                networkRepository = networkRepository,
                serverRepository = serverRepository,
                nodeRepository = nodeRepository,
                userRepository = UserRepositoryImpl(),
                groupRepository = GroupRepositoryImpl()
            )
            val provisioning = ServerProvisioning(
                serverRepository = serverRepository,
                nodeRepository = nodeRepository,
                networkRepository = networkRepository,
                settingsProvider = SettingsProvider(settingsRepository),
                portAllocator = createTestPortAllocator(repos.portRepository),
                extraPortRepository = repos.extraPortRepository,
                envVarsRepository = repos.envVarsRepository,
                modRepository = repos.modRepository,
                networkService = networkService,
                serverHostnames = serverHostnames
            )
            serversRoutes(
                ServerService(
                    gateway = gateway,
                    serverRepository = serverRepository,
                    nodeRepository = nodeRepository,
                    networkRepository = networkRepository,
                    settingsProvider = SettingsProvider(settingsRepository),
                    specSync = specSync,
                    modRepository = repos.modRepository,
                    proxyBackendRepository = repos.proxyBackendRepository,
                    cloneDataService = cloneDataService,
                    extraPortRepository = repos.extraPortRepository
                ),
                provisioning,
                ServerQueryService(
                    serverRepository = serverRepository,
                    userRepository = UserRepositoryImpl(),
                    groupRepository = GroupRepositoryImpl(),
                    containerMetricsRepository = repos.containerMetricsRepository,
                    migrationRepository = repos.migrationRepository,
                    statusHistoryRepository = repos.statusHistoryRepository
                ),
                lifecycleService,
                exposureService,
                serverHostnames,
                ExportService(
                    serverRepository = serverRepository,
                    networkRepository = networkRepository,
                    envVarsRepository = repos.envVarsRepository,
                    modRepository = repos.modRepository,
                    extraPortRepository = repos.extraPortRepository,
                    proxyBackendRepository = repos.proxyBackendRepository,
                    provisioning = provisioning,
                    networkService = networkService
                ),
                cloneDataService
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
            }[Groups.id].let { Uuid.parse(it.toString()) }
            nodes.forEach { node ->
                GroupPermissions.insert {
                    it[GroupPermissions.groupId] = EntityID(groupId, Groups)
                    it[GroupPermissions.permission] = node
                }
            }
            groupId
        }

        fun tokenFor(userId: Uuid, username: String = "admin"): String = jwtManager.generate(TokenClaims(userId = userId, name = username, email = "$username@example.com", groups = emptyList()))

        fun createNode(hostname: String = "node-1", status: String = "ACTIVE", totalRamMb: Int = 8192, totalCpuMillicores: Int = 0, portStart: Int = 25565, portEnd: Int = 25600): Uuid = transaction {
            Nodes.insert {
                it[Nodes.hostname] = hostname
                it[Nodes.displayName] = hostname
                it[Nodes.publicIp] = "1.2.3.4"
                it[Nodes.privateIp] = "10.0.0.1"
                it[Nodes.tokenHash] = "aa${
                    hostname.hashCode()
                        .toString(16)
                        .padStart(62, '0')
                }".take(64)
                it[Nodes.status] = status
                it[Nodes.totalRamMb] = totalRamMb
                it[Nodes.totalCpuMillicores] = totalCpuMillicores
                it[Nodes.portRangeStart] = portStart
                it[Nodes.portRangeEnd] = portEnd
            }[Nodes.id].let { Uuid.parse(it.toString()) }
        }

        fun createNetwork(name: String = "net-1"): Uuid = transaction {
            ServerNetworks.insert {
                it[ServerNetworks.name] = name
            }[ServerNetworks.id].let { Uuid.parse(it.toString()) }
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

        fun seedStatusEvent(serverId: Uuid, status: String, recordedAt: String) = transaction {
            ServerStatusEvents.insert {
                it[ServerStatusEvents.serverId] = EntityID(serverId, Servers)
                it[ServerStatusEvents.status] = status
                it[ServerStatusEvents.recordedAt] = kotlinx.datetime.LocalDateTime.parse(recordedAt)
            }
        }

        fun createServer(
            nodeId: Uuid,
            name: String = "server-${Uuid.random()}",
            networkId: Uuid? = null,
            status: String = "STOPPED",
            memoryMb: Int = 1024,
            port: Int = 25565,
            mcVersion: String = "1.21.4",
            serverType: String = "VANILLA"
        ): Uuid = transaction {
            Servers.insert {
                it[Servers.nodeId] = nodeId
                it[Servers.networkId] = networkId
                it[Servers.name] = name
                it[Servers.displayName] = name
                it[Servers.serverType] = serverType
                it[Servers.mcVersion] = mcVersion
                it[Servers.hostPort] = port
                it[Servers.memoryMb] = memoryMb
                it[Servers.cpuLimitMillicores] = 0
                it[Servers.status] = status
            }[Servers.id].let { Uuid.parse(it.toString()) }
        }

        fun serverImportBody(nodeId: Uuid, name: String = "imported", networkId: Uuid? = null, expiresAt: String? = null, mods: Boolean = false, backupSchedule: String? = null): String {
            val extras = buildList {
                if (expiresAt != null) add("\"expires_at\":\"$expiresAt\"")
                if (mods) add("\"mods\":[{\"modrinth_project_id\":\"proj\",\"display_name\":\"Mod\",\"pin_strategy\":\"LATEST\"}]")
                if (backupSchedule != null) add("\"backup_schedule\":\"$backupSchedule\"")
            }.joinToString(",")
            val extraPart = if (extras.isEmpty()) "" else ",$extras"
            val networkPart = if (networkId != null) ",\"network_id\":\"$networkId\"" else ""
            val data = """{"exported_at":"2026-01-01T00:00:00Z","name":"$name","display_name":"$name","server_type":"VANILLA",""" +
                """"mc_version":"1.21.4","itzg_image_tag":"latest","memory_mb":512,"cpu_limit_millicores":0,""" +
                """"config_mode":"MANAGED","stop_command":"stop"$extraPart}"""
            return """{"data":$data,"node_id":"$nodeId"$networkPart}"""
        }

        fun setExpiry(id: Uuid, value: kotlinx.datetime.LocalDateTime? = null) = transaction {
            Server.findById(id)
                ?.let { it.expiresAt = value }
        }

        fun setDnsSettings(zoneId: String = "a".repeat(32), suffix: String = "example.com") = transaction {
            SystemSettings.upsert {
                it[SystemSettings.key] = "dns_zone_id"
                it[SystemSettings.value] = zoneId
            }
            SystemSettings.upsert {
                it[SystemSettings.key] = "dns_domain_suffix"
                it[SystemSettings.value] = suffix
            }
        }

        fun setExposure(id: Uuid, exposedExternally: Boolean, publicSubdomain: String? = null, dnsRecordId: String? = null, dnsRecordName: String? = null) = transaction {
            Server.findById(id)?.let {
                it.exposedExternally = exposedExternally
                it.publicSubdomain = publicSubdomain
                it.dnsRecordId = dnsRecordId
                it.dnsRecordName = dnsRecordName
            }
        }

        // ── GET /servers ─────────────────────────────────────────────────────────

        test("GET servers returns 401 without token") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val resp = client.get("/api/servers")
                resp.status shouldBe HttpStatusCode.Unauthorized
            }
        }

        test("GET servers returns empty list for user with no permissions") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                val nodeId = createNode()
                createServer(nodeId, "hidden")
                val resp = client.get("/api/servers") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.OK
                resp.body<List<JsonObject>>().size shouldBe 0
            }
        }

        test("GET servers returns all servers for global viewer") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Viewer")
                val nodeId = createNode()
                createServer(nodeId, "s1")
                createServer(nodeId, "s2")
                val resp = client.get("/api/servers") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.OK
                val body = resp.body<List<JsonObject>>()
                body.size shouldBe 2
                val names = body.map { it["name"]!!.jsonPrimitive.content }
                    .toSet()
                names shouldBe setOf("s1", "s2")
            }
        }

        test("GET servers includes is_migrating field") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Viewer")
                val nodeId = createNode()
                val serverId = createServer(nodeId, "migrating-server")
                transaction {
                    ServerMigrations.insert {
                        it[ServerMigrations.serverId] = EntityID(serverId, Servers)
                        it[ServerMigrations.sourceNodeId] = nodeId
                        it[ServerMigrations.targetNodeId] = nodeId
                        it[ServerMigrations.status] = "RUNNING"
                    }
                }
                val resp = client.get("/api/servers") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.OK
                val server = resp.body<List<JsonObject>>()
                    .first { it["name"]!!.jsonPrimitive.content == "migrating-server" }
                server["is_migrating"]!!.jsonPrimitive.content shouldBe "true"
            }
        }

        // ── POST /servers ─────────────────────────────────────────────────────────

        test("POST servers returns 403 without server-create") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Viewer")
                val nodeId = createNode()
                val resp = client.post("/api/servers") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"s","node_id":"$nodeId","server_type":"VANILLA","memory_mb":1024}""")
                }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("POST servers returns 403 when setting expires_at without server-expires permission") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                val groupId = createGroupWithPermissions("CreateOnly", "server.create")
                transaction {
                    UserGroupAssignments.insert {
                        it[UserGroupAssignments.userId] = userId
                        it[UserGroupAssignments.groupId] = EntityID(groupId, Groups)
                        it[UserGroupAssignments.scopeType] = "GLOBAL"
                    }
                }
                val nodeId = createNode()
                val resp = client.post("/api/servers") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"s","node_id":"$nodeId","server_type":"VANILLA","memory_mb":1024,"expires_at":"2026-01-01T00:00:00Z"}""")
                }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("POST servers stores expires_at when user has server-expires") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val resp = client.post("/api/servers") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"expiring","node_id":"$nodeId","server_type":"VANILLA","memory_mb":1024,"expires_at":"2027-03-15T09:30:00Z"}""")
                }
                resp.status shouldBe HttpStatusCode.Created
                val body = resp.body<JsonObject>()
                kotlin.time.Instant.parse(body["expires_at"]!!.jsonPrimitive.content) shouldBe
                    kotlin.time.Instant.parse("2027-03-15T09:30:00Z")

                val stored = transaction {
                    Servers.selectAll()
                        .where { Servers.name eq "expiring" }
                        .first()
                }
                stored[Servers.expiresAt] shouldBe kotlinx.datetime.LocalDateTime(2027, 3, 15, 9, 30, 0)
            }
        }

        test("POST servers returns 422 for invalid expires_at") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val resp = client.post("/api/servers") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"srv","node_id":"$nodeId","server_type":"VANILLA","memory_mb":512,"expires_at":"not-a-date"}""")
                }
                resp.status shouldBe HttpStatusCode.UnprocessableEntity
            }
        }

        test("POST servers creates server and allocates port") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val resp = client.post("/api/servers") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"new-server","display_name":"New Server","node_id":"$nodeId","server_type":"PAPER","memory_mb":2048,"cpu_limit_millicores":0}""")
                }
                resp.status shouldBe HttpStatusCode.Created
                val body = resp.body<JsonObject>()
                body["name"]!!.jsonPrimitive.content shouldBe "new-server"
                body["display_name"]!!.jsonPrimitive.content shouldBe "New Server"
                body["server_type"]!!.jsonPrimitive.content shouldBe "PAPER"
                body["host_port"]!!.jsonPrimitive.content.toInt() shouldBe 25565
                body["is_migrating"]!!.jsonPrimitive.content shouldBe "false"
                body["id"] shouldNotBe null

                val portCount = transaction {
                    PortRegistry.selectAll()
                        .where { PortRegistry.nodeId eq nodeId }
                        .count()
                }
                portCount shouldBe 1L
            }
        }

        test("POST servers allocates sequential ports") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode(totalRamMb = 8192)
                repeat(3) { i ->
                    val resp = client.post("/api/servers") {
                        bearerAuth(tokenFor(userId))
                        contentType(ContentType.Application.Json)
                        setBody("""{"name":"srv-$i","node_id":"$nodeId","server_type":"VANILLA","memory_mb":512}""")
                    }
                    resp.status shouldBe HttpStatusCode.Created
                    val port = resp.body<JsonObject>()["host_port"]!!.jsonPrimitive.content.toInt()
                    port shouldBe 25565 + i
                }
            }
        }

        test("POST servers creates a CUSTOM server with custom jar, port and UDP protocol") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode(totalRamMb = 8192)
                val resp = client.post("/api/servers") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody(
                        """{
                        "name":"custom-srv",
                        "node_id":"$nodeId",
                        "server_type":"CUSTOM",
                        "mc_version":"1.21.4",
                        "memory_mb":1024,
                        "cpu_limit_millicores":0,
                        "custom_server_jar":"/data/my-server.jar",
                        "container_listen_port":25566,
                        "container_protocol":"UDP",
                        "disable_healthcheck":true,
                        "force_redownload":true
                    }"""
                    )
                }
                resp.status shouldBe HttpStatusCode.Created
                val body = resp.body<JsonObject>()
                body["server_type"]!!.jsonPrimitive.content shouldBe "CUSTOM"
                body["custom_server_jar"]!!.jsonPrimitive.content shouldBe "/data/my-server.jar"
                body["container_listen_port"]!!.jsonPrimitive.content.toInt() shouldBe 25566
                body["container_protocol"]!!.jsonPrimitive.content shouldBe "UDP"
                body["disable_healthcheck"]!!.jsonPrimitive.content shouldBe "true"
                body["force_redownload"]!!.jsonPrimitive.content shouldBe "true"
                body["config_mode"]!!.jsonPrimitive.content shouldBe "MANUAL"

                val serverId = body["id"]!!.jsonPrimitive.content
                val portProtocol = transaction {
                    PortRegistry.selectAll()
                        .where { PortRegistry.serverId eq Uuid.parse(serverId) }
                        .firstOrNull()
                        ?.get(PortRegistry.protocol)
                }
                portProtocol shouldBe "UDP"
            }
        }

        test("POST servers creates a CUSTOM server with TCP+UDP protocol and reserves both transports") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode(totalRamMb = 8192)
                val resp = client.post("/api/servers") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody(
                        """{
                        "name":"custom-both",
                        "node_id":"$nodeId",
                        "server_type":"CUSTOM",
                        "mc_version":"1.21.4",
                        "memory_mb":1024,
                        "custom_server_jar":"/data/my-server.jar",
                        "container_listen_port":25566,
                        "container_protocol":"BOTH"
                    }"""
                    )
                }
                resp.status shouldBe HttpStatusCode.Created
                val body = resp.body<JsonObject>()
                body["container_protocol"]!!.jsonPrimitive.content shouldBe "BOTH"

                val protocols = transaction {
                    PortRegistry.selectAll()
                        .where { PortRegistry.serverId eq Uuid.parse(body["id"]!!.jsonPrimitive.content) }
                        .map { it[PortRegistry.protocol] }
                        .toSet()
                }
                protocols shouldBe setOf("TCP", "UDP")
            }
        }

        test("POST servers returns 422 for CUSTOM without custom_server_jar") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode(totalRamMb = 8192)
                val resp = client.post("/api/servers") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"custom-missing-jar","node_id":"$nodeId","server_type":"CUSTOM","memory_mb":1024}""")
                }
                resp.status shouldBe HttpStatusCode.UnprocessableEntity
            }
        }

        test("POST servers returns 422 for invalid container_protocol") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode(totalRamMb = 8192)
                val resp = client.post("/api/servers") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody(
                        """{
                        "name":"custom-bad-proto",
                        "node_id":"$nodeId",
                        "server_type":"CUSTOM",
                        "memory_mb":1024,
                        "custom_server_jar":"/data/a.jar",
                        "container_protocol":"SCTP"
                    }"""
                    )
                }
                resp.status shouldBe HttpStatusCode.UnprocessableEntity
            }
        }

        test("POST servers returns 422 when node not ACTIVE") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode(status = "PENDING")
                val resp = client.post("/api/servers") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"srv","node_id":"$nodeId","server_type":"VANILLA","memory_mb":1024}""")
                }
                resp.status shouldBe HttpStatusCode.UnprocessableEntity
            }
        }

        test("POST servers returns 409 when insufficient RAM") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode(totalRamMb = 2048)
                createServer(nodeId, memoryMb = 1024)
                val resp = client.post("/api/servers") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"big","node_id":"$nodeId","server_type":"VANILLA","memory_mb":1025}""")
                }
                resp.status shouldBe HttpStatusCode.Conflict
            }
        }

        test("POST servers returns 409 on duplicate name") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                createServer(nodeId, "dup-name")
                val resp = client.post("/api/servers") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"dup-name","node_id":"$nodeId","server_type":"VANILLA","memory_mb":512}""")
                }
                resp.status shouldBe HttpStatusCode.Conflict
            }
        }

        test("POST servers returns 422 for an invalid server name") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val resp = client.post("/api/servers") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"Bad_Name","node_id":"$nodeId","server_type":"VANILLA","memory_mb":512}""")
                }
                resp.status shouldBe HttpStatusCode.UnprocessableEntity
            }
        }

        test("POST servers returns 422 for a server name longer than 63 characters") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val longName = "a".repeat(64)
                val resp = client.post("/api/servers") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"$longName","node_id":"$nodeId","server_type":"VANILLA","memory_mb":512}""")
                }
                resp.status shouldBe HttpStatusCode.UnprocessableEntity
            }
        }

        test("POST servers returns 422 for a name under the reserved container prefix") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val resp = client.post("/api/servers") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"craftpanel-router","node_id":"$nodeId","server_type":"VANILLA","memory_mb":512}""")
                }
                resp.status shouldBe HttpStatusCode.UnprocessableEntity
            }
        }

        test("POST servers returns 422 for invalid node_id") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val resp = client.post("/api/servers") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"srv","node_id":"not-a-uuid","server_type":"VANILLA","memory_mb":512}""")
                }
                resp.status shouldBe HttpStatusCode.UnprocessableEntity
            }
        }

        test("POST servers returns 422 for nonexistent network_id") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val fakeNetId = Uuid.random()
                val resp = client.post("/api/servers") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"srv","node_id":"$nodeId","network_id":"$fakeNetId","server_type":"VANILLA","memory_mb":512}""")
                }
                resp.status shouldBe HttpStatusCode.UnprocessableEntity
            }
        }

        test("POST servers stores mc_version and itzg_image_tag") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val resp = client.post("/api/servers") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"versioned","node_id":"$nodeId","server_type":"PAPER","mc_version":"1.21.4","itzg_image_tag":"java21","memory_mb":1024}""")
                }
                resp.status shouldBe HttpStatusCode.Created
                val body = resp.body<JsonObject>()
                body["mc_version"]!!.jsonPrimitive.content shouldBe "1.21.4"
                body["itzg_image_tag"]!!.jsonPrimitive.content shouldBe "java21"
            }
        }

        test("POST servers derives stop_command for proxy types") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val resp = client.post("/api/servers") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"proxy-srv","node_id":"$nodeId","server_type":"VELOCITY","memory_mb":512}""")
                }
                resp.status shouldBe HttpStatusCode.Created
                val id = Uuid.parse(resp.body<JsonObject>()["id"]!!.jsonPrimitive.content)
                val row = transaction {
                    Servers.selectAll()
                        .where { Servers.id eq id }
                        .first()
                }
                row[Servers.stopCommand] shouldBe "end"
            }
        }

        test("POST servers sets a default proxy_motd for proxy types") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val resp = client.post("/api/servers") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"proxy-motd-srv","node_id":"$nodeId","server_type":"VELOCITY","memory_mb":512}""")
                }
                resp.status shouldBe HttpStatusCode.Created
                val id = Uuid.parse(resp.body<JsonObject>()["id"]!!.jsonPrimitive.content)
                val row = transaction {
                    Servers.selectAll()
                        .where { Servers.id eq id }
                        .first()
                }
                row[Servers.proxyMotd] shouldBe "Velocity powered by CraftPanel"
            }
        }

        // ── GET /servers/{id} ────────────────────────────────────────────────────

        test("GET server by id returns 404 for unknown") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Viewer")
                val resp = client.get("/api/servers/${Uuid.random()}") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.NotFound
            }
        }

        test("GET server by id returns full object for viewer") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Viewer")
                val nodeId = createNode()
                val serverId = createServer(nodeId, "detail-srv")
                val resp = client.get("/api/servers/$serverId") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.OK
                val body = resp.body<JsonObject>()
                body["name"]!!.jsonPrimitive.content shouldBe "detail-srv"
                body["is_migrating"] shouldNotBe null
                body["host_port"] shouldNotBe null
                body["created_at"] shouldNotBe null
                body["updated_at"] shouldNotBe null
            }
        }

        test("GET server by id returns 403 for user with no permissions") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                val nodeId = createNode()
                val serverId = createServer(nodeId, "private-srv")
                val resp = client.get("/api/servers/$serverId") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("GET server status-history returns transitions newest first") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Viewer")
                val nodeId = createNode()
                val serverId = createServer(nodeId, "hist-srv")
                seedStatusEvent(serverId, "STOPPED", "2025-01-01T00:00:00")
                seedStatusEvent(serverId, "STARTING", "2025-01-01T00:01:00")
                seedStatusEvent(serverId, "HEALTHY", "2025-01-01T00:02:00")

                val resp = client.get("/api/servers/$serverId/status-history") { bearerAuth(tokenFor(userId)) }

                resp.status shouldBe HttpStatusCode.OK
                val body = resp.body<JsonObject>()
                body["server_id"]!!.jsonPrimitive.content shouldBe serverId.toString()
                val events = body["events"]!!.jsonArray
                events.size shouldBe 3
                events[0].jsonObject["status"]!!.jsonPrimitive.content shouldBe "HEALTHY"
                events[2].jsonObject["status"]!!.jsonPrimitive.content shouldBe "STOPPED"
            }
        }

        test("GET server status-history returns 403 for user with no permissions") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                val nodeId = createNode()
                val serverId = createServer(nodeId, "hist-private-srv")
                val resp = client.get("/api/servers/$serverId/status-history") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        // ── PATCH /servers/{id} ──────────────────────────────────────────────────
        test("PATCH server returns 403 without server-configure") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Viewer")
                val nodeId = createNode()
                val serverId = createServer(nodeId)
                val resp = client.patch("/api/servers/$serverId") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"display_name":"New Name"}""")
                }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("PATCH server updates display_name") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, "to-patch")
                val resp = client.patch("/api/servers/$serverId") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"display_name":"Patched Name"}""")
                }
                resp.status shouldBe HttpStatusCode.NoContent
                val row = transaction {
                    Servers.selectAll()
                        .where { Servers.id eq serverId }
                        .first()
                }
                row[Servers.displayName] shouldBe "Patched Name"
            }
        }

        test("PATCH server container_protocol syncs the primary port registry rows") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, port = 25599)
                transaction {
                    PortRegistry.insert {
                        it[PortRegistry.nodeId] = nodeId
                        it[PortRegistry.port] = 25599
                        it[PortRegistry.protocol] = "TCP"
                        it[PortRegistry.serverId] = EntityID(serverId, Servers)
                    }
                }

                val toBoth = client.patch("/api/servers/$serverId") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"container_protocol":"BOTH"}""")
                }
                toBoth.status shouldBe HttpStatusCode.NoContent
                transaction {
                    PortRegistry.selectAll()
                        .where { PortRegistry.serverId eq serverId }
                        .map { it[PortRegistry.protocol] }
                        .toSet()
                } shouldBe setOf("TCP", "UDP")

                val toUdp = client.patch("/api/servers/$serverId") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"container_protocol":"UDP"}""")
                }
                toUdp.status shouldBe HttpStatusCode.NoContent
                transaction {
                    PortRegistry.selectAll()
                        .where { PortRegistry.serverId eq serverId }
                        .map { it[PortRegistry.protocol] }
                        .toSet()
                } shouldBe setOf("UDP")
                // The host port is stable across protocol changes.
                transaction {
                    Servers.selectAll()
                        .where { Servers.id eq serverId }
                        .first()[Servers.hostPort]
                } shouldBe 25599
            }
        }

        test("PATCH server clears network_id when null") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val netId = createNetwork()
                val serverId = createServer(nodeId, networkId = netId)
                val resp = client.patch("/api/servers/$serverId") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"network_id":""}""")
                }
                resp.status shouldBe HttpStatusCode.NoContent
                val row = transaction {
                    Servers.selectAll()
                        .where { Servers.id eq serverId }
                        .first()
                }
                row[Servers.networkId] shouldBe null
            }
        }

        test("PATCH server skips network_id when key absent") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val netId = createNetwork()
                val serverId = createServer(nodeId, networkId = netId)
                val resp = client.patch("/api/servers/$serverId") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"display_name":"No Network Change"}""")
                }
                resp.status shouldBe HttpStatusCode.NoContent
                val row = transaction {
                    Servers.selectAll()
                        .where { Servers.id eq serverId }
                        .first()
                }
                row[Servers.networkId]?.value shouldBe netId
            }
        }

        test("PATCH server returns 422 for nonexistent network_id") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId)
                val fakeNetId = Uuid.random()
                val resp = client.patch("/api/servers/$serverId") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"network_id":"$fakeNetId"}""")
                }
                resp.status shouldBe HttpStatusCode.UnprocessableEntity
            }
        }

        test("PATCH server changes server_type and resets type-exclusive fields") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, "retype-me", serverType = "PAPER")
                transaction {
                    Servers.update({ Servers.id eq serverId }) {
                        it[Servers.containerListenPort] = 25570
                    }
                }

                val resp = client.patch("/api/servers/$serverId") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"server_type":"VELOCITY"}""")
                }
                resp.status shouldBe HttpStatusCode.NoContent

                val row = transaction {
                    Servers.selectAll()
                        .where { Servers.id eq serverId }
                        .first()
                }
                row[Servers.serverType] shouldBe "VELOCITY"
                row[Servers.containerListenPort] shouldBe null
                row[Servers.stopCommand] shouldBe "end"
                row[Servers.configMode] shouldBe "MANAGED"
            }
        }

        test("PATCH server rejects a type change while the server is running") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, "running-retype", status = "HEALTHY", serverType = "PAPER")

                val resp = client.patch("/api/servers/$serverId") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"server_type":"FABRIC"}""")
                }
                resp.status shouldBe HttpStatusCode.Conflict
                val row = transaction {
                    Servers.selectAll()
                        .where { Servers.id eq serverId }
                        .first()
                }
                row[Servers.serverType] shouldBe "PAPER"
            }
        }

        test("PATCH server rejects a type change that invalidates enabled mods") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, "modded-retype", serverType = "FABRIC")
                transaction {
                    ServerMods.insert {
                        it[ServerMods.serverId] = EntityID(serverId, Servers)
                        it[ServerMods.modrinthProjectId] = "fabric-api"
                        it[ServerMods.displayName] = "Fabric API"
                        it[ServerMods.pinStrategy] = "LATEST"
                        it[ServerMods.enabled] = true
                    }
                }

                val resp = client.patch("/api/servers/$serverId") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"server_type":"PAPER"}""")
                }
                resp.status shouldBe HttpStatusCode.Conflict
                val row = transaction {
                    Servers.selectAll()
                        .where { Servers.id eq serverId }
                        .first()
                }
                row[Servers.serverType] shouldBe "FABRIC"
            }
        }

        test("PATCH server rejects changing a proxy with backends to a non-proxy type") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val proxyId = createServer(nodeId, "proxy-retype", serverType = "VELOCITY")
                val backendId = createServer(nodeId, "backend-1", serverType = "PAPER")
                transaction {
                    ProxyBackends.insert {
                        it[ProxyBackends.proxyServerId] = EntityID(proxyId, Servers)
                        it[ProxyBackends.backendServerId] = EntityID(backendId, Servers)
                        it[ProxyBackends.backendName] = "backend-1"
                        it[ProxyBackends.order] = 0
                    }
                }

                val resp = client.patch("/api/servers/$proxyId") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"server_type":"PAPER"}""")
                }
                resp.status shouldBe HttpStatusCode.Conflict
                val row = transaction {
                    Servers.selectAll()
                        .where { Servers.id eq proxyId }
                        .first()
                }
                row[Servers.serverType] shouldBe "VELOCITY"
            }
        }

        // ── PATCH /servers/{id}/data-dir ─────────────────────────────────────────

        test("PATCH data-dir returns 403 for Server Admin (super-admin-only)") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Server Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId)
                val resp = client.patch("/api/servers/$serverId/data-dir") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"data_dir_name":"custom-dir"}""")
                }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("PATCH data-dir sets the override for Super Admin") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId)
                val resp = client.patch("/api/servers/$serverId/data-dir") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"data_dir_name":"custom-dir"}""")
                }
                resp.status shouldBe HttpStatusCode.OK
                resp.body<JsonObject>()["data_dir_name"]!!.jsonPrimitive.content shouldBe "custom-dir"
                transaction {
                    Servers.selectAll()
                        .where { Servers.id eq serverId }
                        .first()[Servers.dataDirName]
                } shouldBe "custom-dir"
            }
        }

        test("PATCH data-dir rebuilds symlinks for the server's node") {
            testApplication {
                val gw = TestAgentGateway()
                testApp { jwtManager -> configureServersTest(gw) }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId)
                val resp = client.patch("/api/servers/$serverId/data-dir") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"data_dir_name":"custom-dir"}""")
                }
                resp.status shouldBe HttpStatusCode.OK
                gw.symlinkRebuilds.contains(nodeId.toString()) shouldBe true
            }
        }

        test("PATCH data-dir clears the override when null") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId)
                transaction {
                    Server.findById(serverId)
                        ?.let { it.dataDirName = "custom-dir" }
                }
                val resp = client.patch("/api/servers/$serverId/data-dir") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"data_dir_name":null}""")
                }
                resp.status shouldBe HttpStatusCode.OK
                val dirField = resp.body<JsonObject>()["data_dir_name"]
                (dirField == null || dirField.toString() == "null") shouldBe true
                transaction {
                    Servers.selectAll()
                        .where { Servers.id eq serverId }
                        .first()[Servers.dataDirName]
                } shouldBe null
            }
        }

        test("PATCH data-dir rejects a name with a path separator") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId)
                val resp = client.patch("/api/servers/$serverId/data-dir") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"data_dir_name":"bad/name"}""")
                }
                resp.status shouldBe HttpStatusCode.UnprocessableEntity
            }
        }

        test("PATCH data-dir rejects a name already in use on the node") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val a = createServer(nodeId, "dir-a")
                val b = createServer(nodeId, "dir-b")
                transaction {
                    Server.findById(a)
                        ?.let { it.dataDirName = "shared-dir" }
                }
                val resp = client.patch("/api/servers/$b/data-dir") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"data_dir_name":"shared-dir"}""")
                }
                resp.status shouldBe HttpStatusCode.Conflict
            }
        }

        // ── DELETE /servers/{id} ─────────────────────────────────────────────────

        test("DELETE server returns 409 when not STOPPED") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "HEALTHY")
                val resp = client.delete("/api/servers/$serverId") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Conflict
            }
        }

        test("DELETE server returns 409 when a start is pending (desired RUNNING, reported STOPPED)") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "STOPPED")
                transaction {
                    Servers.update({ Servers.id eq serverId }) { it[Servers.desiredStatus] = "RUNNING" }
                }
                // Synthesized status is STARTING, so deletion must be rejected.
                val resp = client.delete("/api/servers/$serverId") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Conflict
            }
        }

        test("DELETE server succeeds when CRASH_LOOPED with a RUNNING intent") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "CRASH_LOOPED")
                transaction {
                    Servers.update({ Servers.id eq serverId }) { it[Servers.desiredStatus] = "RUNNING" }
                }
                // A crash-looped container is stopped and settled — it must be deletable.
                val resp = client.delete("/api/servers/$serverId") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.NoContent
            }
        }

        test("DELETE server removes server and port registry entry") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, "to-delete", status = "STOPPED")
                transaction {
                    PortRegistry.insert {
                        it[PortRegistry.nodeId] = nodeId
                        it[PortRegistry.port] = 25565
                        it[PortRegistry.protocol] = "TCP"
                        it[PortRegistry.serverId] = EntityID(serverId, Servers)
                    }
                }
                val resp = client.delete("/api/servers/$serverId") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.NoContent

                val serverExists = transaction {
                    Servers.selectAll()
                        .where { Servers.id eq serverId }
                        .firstOrNull() != null
                }
                serverExists shouldBe false
                val portExists = transaction {
                    PortRegistry.selectAll()
                        .where { PortRegistry.serverId eq serverId }
                        .firstOrNull() != null
                }
                portExists shouldBe false
            }
        }

        test("DELETE server sends removeContainer with deleteData=true so the agent cleans up files") {
            testApplication {
                val gateway = TestAgentGateway()
                testApp { jwtManager -> configureServersTest(gateway) }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, "to-delete-with-files", status = "STOPPED")

                val resp = client.delete("/api/servers/$serverId") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.NoContent

                val sentRemove = gateway.sent.map { it.second }
                    .single { it.hasRemoveContainer() }.removeContainer
                sentRemove.serverId shouldBe serverId.toString()
                sentRemove.deleteData shouldBe true
            }
        }

        test("DELETE server returns 404 for unknown") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val resp = client.delete("/api/servers/${Uuid.random()}") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.NotFound
            }
        }

        // ── PATCH /servers/{id}/resources ────────────────────────────────────────

        test("PATCH resources returns 403 without server-resources permission") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Server Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId)
                val resp = client.patch("/api/servers/$serverId/resources") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"memory_mb":2048,"cpu_limit_millicores":0}""")
                }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("PATCH resources updates memory and cpu") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode(totalRamMb = 8192)
                val serverId = createServer(nodeId, memoryMb = 1024)
                val resp = client.patch("/api/servers/$serverId/resources") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"memory_mb":3000,"cpu_limit_millicores":512}""")
                }
                resp.status shouldBe HttpStatusCode.NoContent
                val row = transaction {
                    Servers.selectAll()
                        .where { Servers.id eq serverId }
                        .first()
                }
                row[Servers.memoryMb] shouldBe 3000
                row[Servers.cpuLimitMillicores] shouldBe 512
                row[Servers.restartPending] shouldBe true
            }
        }

        test("PATCH resources returns 409 when insufficient RAM") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode(totalRamMb = 4096)
                createServer(nodeId, "other", memoryMb = 2048, port = 25566)
                val serverId = createServer(nodeId, "target", memoryMb = 1024)
                val resp = client.patch("/api/servers/$serverId/resources") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"memory_mb":3000,"cpu_limit_millicores":0}""")
                }
                resp.status shouldBe HttpStatusCode.Conflict
            }
        }

        test("PATCH resources validates memory_mb positive") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId)
                val resp = client.patch("/api/servers/$serverId/resources") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"memory_mb":0,"cpu_limit_millicores":0}""")
                }
                resp.status shouldBe HttpStatusCode.UnprocessableEntity
            }
        }

        // ── PATCH /servers/{id}/exposure ─────────────────────────────────────────

        test("PATCH exposure persists values") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, "expose-me")
                setDnsSettings()
                val resp = client.patch("/api/servers/$serverId/exposure") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"exposed_externally":true,"public_subdomain":"myserver"}""")
                }
                resp.status shouldBe HttpStatusCode.NoContent
                val row = transaction {
                    Servers.selectAll()
                        .where { Servers.id eq serverId }
                        .first()
                }
                row[Servers.exposedExternally] shouldBe true
                row[Servers.publicSubdomain] shouldBe "myserver"
            }
        }

        test("PATCH exposure returns 422 when neither a managed subdomain nor a custom hostname is given") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, "expose-me")
                val resp = client.patch("/api/servers/$serverId/exposure") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"exposed_externally":true}""")
                }
                // An exposed server must carry at least one routable name — managed or custom —
                // otherwise it would be "exposed" in name only and unreachable (and previously
                // would have silently received a guessable <id>.mc.internal routing label).
                resp.status shouldBe HttpStatusCode.UnprocessableEntity
            }
        }

        test("PATCH exposure while running defers the restart and flags restart_pending") {
            val gw = TestAgentGateway()
            testApplication {
                testApp { jwtManager -> configureServersTest(gw) }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, "expose-me", status = "HEALTHY")
                val resp = client.patch("/api/servers/$serverId/exposure") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"exposed_externally":true,"public_subdomain":"myserver","custom_hostname":"play.example.com"}""")
                }
                resp.status shouldBe HttpStatusCode.NoContent
                // The agent receives the refreshed spec (so a later recreate picks up the new label)
                // but is NOT told to restart.
                gw.sent.size shouldBe 1
                gw.sent[0].second.serverDesiredState.forceRestart shouldBe false
                transaction {
                    Servers.selectAll()
                        .where { Servers.id eq serverId }
                        .first()[Servers.restartPending]
                } shouldBe true
            }
        }

        test("PATCH exposure persists multiple custom hostnames comma-joined") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, "multi-host")
                val resp = client.patch("/api/servers/$serverId/exposure") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"exposed_externally":true,"custom_hostname":" a.example.com , b.example.com ,a.example.com "}""")
                }
                resp.status shouldBe HttpStatusCode.NoContent
                val row = transaction {
                    Servers.selectAll()
                        .where { Servers.id eq serverId }
                        .first()
                }
                row[Servers.customHostname] shouldBe "a.example.com,b.example.com"
            }
        }

        test("PATCH exposure returns 422 when a custom hostname is already in another server's list") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val s1 = createServer(nodeId, "host-a", port = 25565)
                val s2 = createServer(nodeId, "host-b", port = 25566)
                client.patch("/api/servers/$s1/exposure") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"exposed_externally":true,"custom_hostname":"a.example.com,b.example.com"}""")
                }
                val resp = client.patch("/api/servers/$s2/exposure") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"exposed_externally":true,"custom_hostname":"c.example.com,b.example.com"}""")
                }
                resp.status shouldBe HttpStatusCode.UnprocessableEntity
            }
        }

        test("PATCH exposure disabling unsets public subdomain and custom hostname") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, "expose-me")
                client.patch("/api/servers/$serverId/exposure") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"exposed_externally":true,"public_subdomain":"myserver","custom_hostname":"play.example.com"}""")
                }
                // The UI keeps the previous field values in state when the box is unchecked, so a
                // stale custom_hostname may ride along — it must still be cleared.
                val resp = client.patch("/api/servers/$serverId/exposure") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"exposed_externally":false,"public_subdomain":"myserver","custom_hostname":"play.example.com"}""")
                }
                resp.status shouldBe HttpStatusCode.NoContent
                val row = transaction {
                    Servers.selectAll()
                        .where { Servers.id eq serverId }
                        .first()
                }
                row[Servers.exposedExternally] shouldBe false
                row[Servers.publicSubdomain] shouldBe null
                row[Servers.customHostname] shouldBe null
                row[Servers.dnsRecordName] shouldBe null
            }
        }

        test("PATCH exposure returns 422 when subdomain already taken") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val s1 = createServer(nodeId, "srv-1", port = 25565)
                val s2 = createServer(nodeId, "srv-2", port = 25566)
                setDnsSettings()
                client.patch("/api/servers/$s1/exposure") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"exposed_externally":true,"public_subdomain":"clash"}""")
                }
                val resp = client.patch("/api/servers/$s2/exposure") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"exposed_externally":true,"public_subdomain":"clash"}""")
                }
                resp.status shouldBe HttpStatusCode.UnprocessableEntity
            }
        }

        test("PATCH exposure returns 403 without server-configure") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Viewer")
                val nodeId = createNode()
                val serverId = createServer(nodeId)
                val resp = client.patch("/api/servers/$serverId/exposure") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"exposed_externally":false}""")
                }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("PATCH exposure returns 422 for a subdomain that is not a single DNS label") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, "bad-sub")
                val resp = client.patch("/api/servers/$serverId/exposure") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"exposed_externally":true,"public_subdomain":"bad_sub!"}""")
                }
                resp.status shouldBe HttpStatusCode.UnprocessableEntity
            }
        }

        test("PATCH exposure returns 422 when the target hostname has a record CraftPanel did not create") {
            testApplication {
                val provider = FakeDnsProvider(existing = mapOf("taken.example.com" to "foreign-id"))
                testApp { _ -> configureServersTest(dnsProvider = provider) }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, "expose-me")
                setDnsSettings()
                val resp = client.patch("/api/servers/$serverId/exposure") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"exposed_externally":true,"public_subdomain":"taken"}""")
                }
                resp.status shouldBe HttpStatusCode.UnprocessableEntity
                provider.created.size shouldBe 0
            }
        }

        test("PATCH exposure renames the record when the target hostname is free") {
            testApplication {
                val provider = FakeDnsProvider()
                testApp { _ -> configureServersTest(dnsProvider = provider) }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, "expose-me")
                setDnsSettings()
                setExposure(serverId, exposedExternally = true, publicSubdomain = "old", dnsRecordId = "rec-old", dnsRecordName = "old.example.com")
                val resp = client.patch("/api/servers/$serverId/exposure") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"exposed_externally":true,"public_subdomain":"new"}""")
                }
                resp.status shouldBe HttpStatusCode.NoContent
                provider.created.map { it.first } shouldBe listOf("new.example.com")
                provider.deleted shouldBe listOf("rec-old")
                transaction {
                    val row = Servers.selectAll().where { Servers.id eq serverId }.first()
                    row[Servers.dnsRecordName] shouldBe "new.example.com"
                    row[Servers.dnsRecordId] shouldBe "rec-new.example.com"
                }
            }
        }

        test("PATCH exposure disabling keeps the record id when the DNS delete fails") {
            testApplication {
                val provider = FakeDnsProvider(failDelete = true)
                testApp { _ -> configureServersTest(dnsProvider = provider) }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, "expose-me")
                setDnsSettings()
                setExposure(serverId, exposedExternally = true, publicSubdomain = "old", dnsRecordId = "rec-old", dnsRecordName = "old.example.com")
                val resp = client.patch("/api/servers/$serverId/exposure") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"exposed_externally":false}""")
                }
                resp.status shouldBe HttpStatusCode.NoContent
                transaction {
                    val row = Servers.selectAll().where { Servers.id eq serverId }.first()
                    row[Servers.exposedExternally] shouldBe false
                    row[Servers.publicSubdomain] shouldBe null
                    row[Servers.dnsRecordId] shouldBe "rec-old"
                    row[Servers.dnsRecordName] shouldBe "old.example.com"
                }
            }
        }

        // ── POST /servers/{id}/start ─────────────────────────────────────────────

        test("POST start returns 401 without token") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val nodeId = createNode()
                val serverId = createServer(nodeId)
                val resp = client.post("/api/servers/$serverId/start")
                resp.status shouldBe HttpStatusCode.Unauthorized
            }
        }

        test("POST start returns 403 without server-start permission") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Viewer")
                val nodeId = createNode()
                val serverId = createServer(nodeId)
                val resp = client.post("/api/servers/$serverId/start") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("POST start returns 404 for unknown server") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val resp = client.post("/api/servers/${Uuid.random()}/start") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.NotFound
            }
        }

        test("POST start returns 409 if server is HEALTHY") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "HEALTHY")
                val resp = client.post("/api/servers/$serverId/start") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Conflict
            }
        }

        test("POST start returns 409 if server is STARTING") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "STARTING")
                val resp = client.post("/api/servers/$serverId/start") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Conflict
            }
        }

        test("POST start returns 409 if server is expired") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "STOPPED")
                setExpiry(serverId, kotlinx.datetime.LocalDateTime(2020, 1, 1, 0, 0, 0))
                val resp = client.post("/api/servers/$serverId/start") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Conflict
            }
        }

        test("POST start returns 409 if server is disabled") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "STOPPED")
                transaction { Servers.update({ Servers.id eq serverId }) { it[Servers.disabled] = true } }
                val resp = client.post("/api/servers/$serverId/start") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Conflict
            }
        }

        test("POST restart returns 409 if server is disabled") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "HEALTHY")
                transaction { Servers.update({ Servers.id eq serverId }) { it[Servers.disabled] = true } }
                val resp = client.post("/api/servers/$serverId/restart") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Conflict
            }
        }

        test("POST start returns 502 when agent not connected") {
            testApplication {
                testApp { jwtManager -> configureServersTest(TestAgentGateway(sendResult = false)) }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "STOPPED")
                val resp = client.post("/api/servers/$serverId/start") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.BadGateway
            }
        }

        test("POST start returns 202 and records desired_status RUNNING") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "STOPPED")
                val resp = client.post("/api/servers/$serverId/start") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Accepted
                val row = transaction {
                    Servers.selectAll()
                        .where { Servers.id eq serverId }
                        .first()
                }
                row[Servers.desiredStatus] shouldBe "RUNNING"
                row[Servers.status] shouldBe "STOPPED"
            }
        }

        test("POST start sends ServerDesiredState envelope with the full runtime spec") {
            val gw = TestAgentGateway()
            testApplication {
                testApp { jwtManager -> configureServersTest(gw) }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "STOPPED")
                val resp = client.post("/api/servers/$serverId/start") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Accepted
                gw.sent.size shouldBe 1
                val msg = gw.sent[0].second
                msg.hasServerDesiredState() shouldBe true
                msg.serverDesiredState.desired shouldBe ServerDesiredState.Desired.RUNNING
                val cmd = msg.serverDesiredState.spec
                cmd.containerName shouldBe "craftpanel-$serverId"
                cmd.image shouldBe "itzg/minecraft-server:latest"
                cmd.envVarsMap["EULA"] shouldBe "TRUE"
            }
        }

        // ── POST /servers/{id}/stop ──────────────────────────────────────────────

        test("POST stop returns 403 without server-stop permission") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Viewer")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "HEALTHY")
                val resp = client.post("/api/servers/$serverId/stop") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("POST stop returns 409 if server is already STOPPED") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "STOPPED")
                val resp = client.post("/api/servers/$serverId/stop") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Conflict
            }
        }

        test("POST stop returns 502 when agent not connected") {
            testApplication {
                testApp { jwtManager -> configureServersTest(TestAgentGateway(sendResult = false)) }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "HEALTHY")
                val resp = client.post("/api/servers/$serverId/stop") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.BadGateway
            }
        }

        test("POST stop returns 202 and sends ServerDesiredState STOPPED") {
            val gw = TestAgentGateway()
            testApplication {
                testApp { jwtManager -> configureServersTest(gw) }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "HEALTHY")
                val resp = client.post("/api/servers/$serverId/stop") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Accepted
                gw.sent.size shouldBe 1
                val msg = gw.sent[0].second
                msg.hasServerDesiredState() shouldBe true
                msg.serverDesiredState.desired shouldBe ServerDesiredState.Desired.STOPPED
                msg.serverDesiredState.spec.containerName shouldBe "craftpanel-$serverId"
            }
        }

        // ── POST /servers/{id}/force-stop ──────────────────────────────────────

        test("POST force-stop returns 403 without server-force_stop permission") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Viewer")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "HEALTHY")
                val resp = client.post("/api/servers/$serverId/force-stop") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("POST force-stop returns 409 if server is already STOPPED") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "STOPPED")
                val resp = client.post("/api/servers/$serverId/force-stop") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Conflict
            }
        }

        test("POST force-stop returns 202 and sends ServerDesiredState STOPPED force=true") {
            val gw = TestAgentGateway()
            testApplication {
                testApp { jwtManager -> configureServersTest(gw) }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "STOPPING")
                val resp = client.post("/api/servers/$serverId/force-stop") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Accepted
                gw.sent.size shouldBe 1
                val msg = gw.sent[0].second
                msg.hasServerDesiredState() shouldBe true
                msg.serverDesiredState.desired shouldBe ServerDesiredState.Desired.STOPPED
                msg.serverDesiredState.force shouldBe true
            }
        }

        // ── POST /servers/{id}/restart ───────────────────────────────────────────

        test("POST restart returns 403 without server-restart permission") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Viewer")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "HEALTHY")
                val resp = client.post("/api/servers/$serverId/restart") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("POST restart returns 502 when agent not connected") {
            testApplication {
                testApp { jwtManager -> configureServersTest(TestAgentGateway(sendResult = false)) }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "HEALTHY")
                val resp = client.post("/api/servers/$serverId/restart") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.BadGateway
            }
        }

        test("POST restart returns 409 if server is expired") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "HEALTHY")
                setExpiry(serverId, kotlinx.datetime.LocalDateTime(2020, 1, 1, 0, 0, 0))
                val resp = client.post("/api/servers/$serverId/restart") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Conflict
            }
        }

        test("POST restart returns 202 and sends ServerDesiredState RUNNING force_restart=true") {
            val gw = TestAgentGateway()
            testApplication {
                testApp { jwtManager -> configureServersTest(gw) }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "HEALTHY")
                val resp = client.post("/api/servers/$serverId/restart") { bearerAuth(tokenFor(userId)) }
                resp.status shouldBe HttpStatusCode.Accepted
                gw.sent.size shouldBe 1
                val msg = gw.sent[0].second
                msg.hasServerDesiredState() shouldBe true
                msg.serverDesiredState.desired shouldBe ServerDesiredState.Desired.RUNNING
                msg.serverDesiredState.forceRestart shouldBe true
                msg.serverDesiredState.spec.containerName shouldBe "craftpanel-$serverId"
            }
        }

        // ── PATCH /servers/{id}/expiration ────────────────────────────────────────

        test("PATCH expiration returns 403 without server-expires permission") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Viewer")
                val nodeId = createNode()
                val serverId = createServer(nodeId)
                val resp = client.patch("/api/servers/$serverId/expiration") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"expires_at":"2026-01-01T00:00:00Z"}""")
                }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("PATCH expiration persists expires_at and returns 204") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId)
                val resp = client.patch("/api/servers/$serverId/expiration") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"expires_at":"2027-06-01T12:00:00Z"}""")
                }
                resp.status shouldBe HttpStatusCode.NoContent
                val row = transaction {
                    Servers.selectAll()
                        .where { Servers.id eq serverId }
                        .first()
                }
                row[Servers.expiresAt] shouldBe kotlinx.datetime.LocalDateTime(2027, 6, 1, 12, 0, 0)
            }
        }

        test("PATCH expiration with null clears expires_at") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId)
                setExpiry(serverId, kotlinx.datetime.LocalDateTime(2027, 6, 1, 12, 0, 0))
                val resp = client.patch("/api/servers/$serverId/expiration") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"expires_at":null}""")
                }
                resp.status shouldBe HttpStatusCode.NoContent
                val row = transaction {
                    Servers.selectAll()
                        .where { Servers.id eq serverId }
                        .first()
                }
                row[Servers.expiresAt] shouldBe null
            }
        }

        test("PATCH expiration returns 422 for invalid date") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId)
                val resp = client.patch("/api/servers/$serverId/expiration") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"expires_at":"banana"}""")
                }
                resp.status shouldBe HttpStatusCode.UnprocessableEntity
            }
        }

        test("PATCH expiration with past date stops a running server") {
            val gw = TestAgentGateway()
            testApplication {
                testApp { jwtManager -> configureServersTest(gw) }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "HEALTHY")
                val resp = client.patch("/api/servers/$serverId/expiration") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"expires_at":"2020-01-01T00:00:00Z"}""")
                }
                resp.status shouldBe HttpStatusCode.NoContent
                gw.sent.size shouldBe 1
                gw.sent[0].second.hasServerDesiredState() shouldBe true
                gw.sent[0].second.serverDesiredState.desired shouldBe ServerDesiredState.Desired.STOPPED
                gw.sent[0].second.serverDesiredState.spec.containerName shouldBe "craftpanel-$serverId"
            }
        }

        test("PATCH expiration with past date does not stop a stopped server") {
            val gw = TestAgentGateway()
            testApplication {
                testApp { jwtManager -> configureServersTest(gw) }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "STOPPED")
                val resp = client.patch("/api/servers/$serverId/expiration") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"expires_at":"2020-01-01T00:00:00Z"}""")
                }
                resp.status shouldBe HttpStatusCode.NoContent
                gw.sent.size shouldBe 0
            }
        }

        test("PATCH expiration returns 404 for unknown server") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val resp = client.patch("/api/servers/${Uuid.random()}/expiration") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"expires_at":"2027-06-01T12:00:00Z"}""")
                }
                resp.status shouldBe HttpStatusCode.NotFound
            }
        }

        // ── PATCH /servers/{id}/disabled ───────────────────────────────────────────

        test("PATCH disabled returns 403 without server.disable permission") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Viewer")
                val nodeId = createNode()
                val serverId = createServer(nodeId)
                val resp = client.patch("/api/servers/$serverId/disabled") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"disabled":true}""")
                }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("PATCH disabled true persists and returns 204") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId)
                val resp = client.patch("/api/servers/$serverId/disabled") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"disabled":true}""")
                }
                resp.status shouldBe HttpStatusCode.NoContent
                val row = transaction {
                    Servers.selectAll()
                        .where { Servers.id eq serverId }
                        .first()
                }
                row[Servers.disabled] shouldBe true
            }
        }

        test("PATCH disabled false re-enables and returns 204") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId)
                transaction { Servers.update({ Servers.id eq serverId }) { it[Servers.disabled] = true } }
                val resp = client.patch("/api/servers/$serverId/disabled") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"disabled":false}""")
                }
                resp.status shouldBe HttpStatusCode.NoContent
                val row = transaction {
                    Servers.selectAll()
                        .where { Servers.id eq serverId }
                        .first()
                }
                row[Servers.disabled] shouldBe false
            }
        }

        test("PATCH disabled true stops a running server") {
            val gw = TestAgentGateway()
            testApplication {
                testApp { jwtManager -> configureServersTest(gw) }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "HEALTHY")
                val resp = client.patch("/api/servers/$serverId/disabled") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"disabled":true}""")
                }
                resp.status shouldBe HttpStatusCode.NoContent
                gw.sent.size shouldBe 1
                gw.sent[0].second.hasServerDesiredState() shouldBe true
                gw.sent[0].second.serverDesiredState.desired shouldBe ServerDesiredState.Desired.STOPPED
                gw.sent[0].second.serverDesiredState.spec.containerName shouldBe "craftpanel-$serverId"
            }
        }

        test("PATCH disabled true does not stop a stopped server") {
            val gw = TestAgentGateway()
            testApplication {
                testApp { jwtManager -> configureServersTest(gw) }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, status = "STOPPED")
                val resp = client.patch("/api/servers/$serverId/disabled") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"disabled":true}""")
                }
                resp.status shouldBe HttpStatusCode.NoContent
                gw.sent.size shouldBe 0
            }
        }

        test("PATCH disabled returns 404 for unknown server") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val resp = client.patch("/api/servers/${Uuid.random()}/disabled") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"disabled":true}""")
                }
                resp.status shouldBe HttpStatusCode.NotFound
            }
        }

        // ── POST /servers/{id}/clone ──────────────────────────────────────────────

        test("POST clone requires server.create permission") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Viewer")
                val nodeId = createNode()
                val sourceId = createServer(nodeId, "source")
                val resp = client.post("/api/servers/$sourceId/clone") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"clone-1"}""")
                }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("POST clone returns 403 when caller cannot view source") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                createGroupWithPermissions("creator", Permission.SERVER_CREATE.node)
                assignGlobalGroup(userId, "creator")
                val nodeId = createNode()
                val sourceId = createServer(nodeId, "source")
                val resp = client.post("/api/servers/$sourceId/clone") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"clone-1"}""")
                }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("POST clone copies config, env vars and mods to a new unique server") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val sourceId = createServer(nodeId, "source", memoryMb = 2048, mcVersion = "1.21.4")
                transaction {
                    ServerEnvVars.insert {
                        it[ServerEnvVars.serverId] = EntityID(sourceId, Servers)
                        it[ServerEnvVars.key] = "EULA"
                        it[ServerEnvVars.value] = "TRUE"
                    }
                    ServerEnvVars.insert {
                        it[ServerEnvVars.serverId] = EntityID(sourceId, Servers)
                        it[ServerEnvVars.key] = "LEVEL"
                        it[ServerEnvVars.value] = "world"
                    }
                    ServerMods.insert {
                        it[ServerMods.serverId] = EntityID(sourceId, Servers)
                        it[ServerMods.modrinthProjectId] = "fabric-api"
                        it[ServerMods.displayName] = "Fabric API"
                        it[ServerMods.pinStrategy] =
                            "LATEST"
                    }
                }

                val resp = client.post("/api/servers/$sourceId/clone") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"clone-1","display_name":"Cloned","description":"a copy"}""")
                }
                resp.status shouldBe HttpStatusCode.Created
                val body = resp.body<JsonObject>()
                body["name"]!!.jsonPrimitive.content shouldBe "clone-1"
                body["display_name"]!!.jsonPrimitive.content shouldBe "Cloned"
                body["description"]!!.jsonPrimitive.content shouldBe "a copy"
                body["server_type"]!!.jsonPrimitive.content shouldBe "VANILLA"
                body["mc_version"]!!.jsonPrimitive.content shouldBe "1.21.4"
                body["memory_mb"]!!.jsonPrimitive.content.toInt() shouldBe 2048

                val newId = Uuid.parse(body["id"]!!.jsonPrimitive.content)
                newId shouldNotBe sourceId
                transaction {
                    Servers.selectAll()
                        .where { Servers.name eq "clone-1" }
                        .count() shouldBe 1L
                    val envVars = repos.envVarsRepository.getEnvVars(newId)
                        .associate { it.key to it.value }
                    envVars["EULA"] shouldBe "TRUE"
                    envVars["LEVEL"] shouldBe "world"
                    repos.modRepository.listMods(newId).size shouldBe 1
                }
            }
        }

        test("POST clone honours a memory override instead of copying the source's") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                // totalRamMb 4096 with the default 1024 reserved leaves 3072 allocatable.
                val nodeId = createNode(totalRamMb = 4096)
                val sourceId = createServer(nodeId, "source", memoryMb = 2048)

                val resp = client.post("/api/servers/$sourceId/clone") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"clone-small","memory_mb":1024}""")
                }
                resp.status shouldBe HttpStatusCode.Created
                resp.body<JsonObject>()["memory_mb"]!!.jsonPrimitive.content.toInt() shouldBe 1024
            }
        }

        test("POST clone returns 409 when a memory override exceeds node capacity") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode(totalRamMb = 4096)
                val sourceId = createServer(nodeId, "source", memoryMb = 2048)

                // Source (2048) + override (2048) exceeds the 3072 allocatable.
                val resp = client.post("/api/servers/$sourceId/clone") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"clone-big","memory_mb":2048}""")
                }
                resp.status shouldBe HttpStatusCode.Conflict
            }
        }

        test("POST clone honours a node_id override") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeA = createNode("node-a")
                val nodeB = createNode("node-b")
                val sourceId = createServer(nodeA, "source")

                val resp = client.post("/api/servers/$sourceId/clone") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"clone-move","node_id":"$nodeB"}""")
                }
                resp.status shouldBe HttpStatusCode.Created
                val cloneId = Uuid.parse(resp.body<JsonObject>()["id"]!!.jsonPrimitive.content)
                repos.serverRepository.findById(cloneId)!!.nodeId shouldBe nodeB
            }
        }

        test("POST clone clears the network when network_id is blank") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val netA = createNetwork("net-a")
                val sourceId = createServer(nodeId, "source", networkId = netA)

                val resp = client.post("/api/servers/$sourceId/clone") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"clone-nonet","network_id":""}""")
                }
                resp.status shouldBe HttpStatusCode.Created
                val cloneId = Uuid.parse(resp.body<JsonObject>()["id"]!!.jsonPrimitive.content)
                repos.serverRepository.findById(cloneId)!!.networkId shouldBe null
            }
        }

        test("POST clone with no network_id keeps the source's network") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val netA = createNetwork("net-a")
                val sourceId = createServer(nodeId, "source", networkId = netA)

                val resp = client.post("/api/servers/$sourceId/clone") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"clone-net","network_id":null}""")
                }
                resp.status shouldBe HttpStatusCode.Created
                val cloneId = Uuid.parse(resp.body<JsonObject>()["id"]!!.jsonPrimitive.content)
                repos.serverRepository.findById(cloneId)!!.networkId shouldBe netA
            }
        }

        test("POST clone without data_copy creates no data-copy job") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val sourceId = createServer(nodeId, "source")

                val resp = client.post("/api/servers/$sourceId/clone") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"clone-config-only"}""")
                }
                resp.status shouldBe HttpStatusCode.Created
                val body = resp.body<JsonObject>()
                body["clone_job"] shouldBe null
                val cloneId = Uuid.parse(body["id"]!!.jsonPrimitive.content)
                repos.cloneRepository.findLatestForServer(cloneId) shouldBe null
            }
        }

        test("POST clone with data_copy creates a job and returns clone_job") {
            testApplication {
                testApp { jwtManager -> configureServersTest(gateway = TestAgentGateway(sendResult = false)) }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val sourceId = createServer(nodeId, "source")

                val resp = client.post("/api/servers/$sourceId/clone") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"clone-with-data","data_copy":{"mode":"all"}}""")
                }
                resp.status shouldBe HttpStatusCode.Created
                val body = resp.body<JsonObject>()
                val cloneId = Uuid.parse(body["id"]!!.jsonPrimitive.content)
                val job = repos.cloneRepository.findLatestForServer(cloneId)
                job.shouldNotBeNull()
                job.mode shouldBe "all"
                body["clone_job"]!!.jsonObject["status"]!!.jsonPrimitive.content shouldBe job.status
            }
        }

        test("POST clone with data_copy requires server.files on the source") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                createGroupWithPermissions("CreateAndViewOnly", "server.create", "server.view")
                assignGlobalGroup(userId, "CreateAndViewOnly")
                val nodeId = createNode()
                val sourceId = createServer(nodeId, "source")

                val resp = client.post("/api/servers/$sourceId/clone") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"clone-no-files","data_copy":{"mode":"all"}}""")
                }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("POST clone with an invalid data_copy mode is rejected before creating the server") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val sourceId = createServer(nodeId, "source")

                val resp = client.post("/api/servers/$sourceId/clone") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"clone-bad-mode","data_copy":{"mode":"everything"}}""")
                }
                resp.status shouldBe HttpStatusCode.UnprocessableEntity
                transaction {
                    Servers.selectAll().where { Servers.name eq "clone-bad-mode" }.count() shouldBe 0L
                }
            }
        }

        test("POST start is rejected while a data copy is active") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val sourceId = createServer(nodeId, "source")
                val serverId = createServer(nodeId, "target")
                repos.cloneRepository.create(serverId, sourceId, nodeId, nodeId, "all", "", "")

                val resp = client.post("/api/servers/$serverId/start") {
                    bearerAuth(tokenFor(userId))
                }
                resp.status shouldBe HttpStatusCode.Conflict
            }
        }

        test("DELETE cancels an active data copy and cascades the job row") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val sourceId = createServer(nodeId, "source")
                val serverId = createServer(nodeId, "target")
                repos.cloneRepository.create(serverId, sourceId, nodeId, nodeId, "all", "", "")

                val resp = client.delete("/api/servers/$serverId") {
                    bearerAuth(tokenFor(userId))
                }
                resp.status shouldBe HttpStatusCode.NoContent
                repos.cloneRepository.findLatestForServer(serverId) shouldBe null
            }
        }

        test("POST clone-data/retry returns 404 when the server never had a copy") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val serverId = createServer(nodeId, "target")

                val resp = client.post("/api/servers/$serverId/clone-data/retry") {
                    bearerAuth(tokenFor(userId))
                }
                resp.status shouldBe HttpStatusCode.NotFound
            }
        }

        test("POST clone-data/retry returns 409 while a copy is active") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val sourceId = createServer(nodeId, "source")
                val serverId = createServer(nodeId, "target")
                repos.cloneRepository.create(serverId, sourceId, nodeId, nodeId, "all", "", "")

                val resp = client.post("/api/servers/$serverId/clone-data/retry") {
                    bearerAuth(tokenFor(userId))
                }
                resp.status shouldBe HttpStatusCode.Conflict
            }
        }

        test("POST clone stores an expires_at override") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val sourceId = createServer(nodeId, "source")

                val resp = client.post("/api/servers/$sourceId/clone") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"clone-exp","expires_at":"2027-03-15T09:30:00Z"}""")
                }
                resp.status shouldBe HttpStatusCode.Created
                val stored = transaction {
                    Servers.selectAll()
                        .where { Servers.name eq "clone-exp" }
                        .first()
                }
                stored[Servers.expiresAt] shouldBe kotlinx.datetime.LocalDateTime(2027, 3, 15, 9, 30, 0)
            }
        }

        test("POST clone returns 403 when setting expires_at without server-expires permission") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                createGroupWithPermissions("CreateAndView", "server.create", "server.view")
                assignGlobalGroup(userId, "CreateAndView")
                val nodeId = createNode()
                val sourceId = createServer(nodeId, "source")

                val resp = client.post("/api/servers/$sourceId/clone") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"clone-exp","expires_at":"2027-01-01T00:00:00Z"}""")
                }
                resp.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("POST clone returns 409 when name is taken") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                val nodeId = createNode()
                val sourceId = createServer(nodeId, "source")
                createServer(nodeId, "taken")
                val resp = client.post("/api/servers/$sourceId/clone") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"taken"}""")
                }
                resp.status shouldBe HttpStatusCode.Conflict
            }
        }

        test("POST clone returns 404 when source missing") {
            testApplication {
                testApp { jwtManager -> configureServersTest() }
                val client = jsonClient()
                val userId = createUser()
                assignGlobalGroup(userId, "Super Admin")
                createNode()
                val missing = Uuid.random()
                val resp = client.post("/api/servers/$missing/clone") {
                    bearerAuth(tokenFor(userId))
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"clone-x"}""")
                }
                resp.status shouldBe HttpStatusCode.NotFound
            }
        }
        context("server-network association requires scoped network.view on the target network") {
            test("POST server with network_id requires network.view on that network (not just server.create)") {
                testApplication {
                    testApp { _ -> configureServersTest() }
                    val client = jsonClient()
                    val userId = createUser()
                    val nodeId = createNode()
                    val netA = createNetwork("net-a")
                    val netB = createNetwork("net-b")
                    createGroupWithPermissions("Server Creator", "server.create")
                    assignGlobalGroup(userId, "Server Creator")
                    createGroupWithPermissions("Scoped Network Viewer", "network.view")
                    assignNetworkGroup(userId, "Scoped Network Viewer", netA)
                    val resp = client.post("/api/servers") {
                        bearerAuth(tokenFor(userId))
                        contentType(ContentType.Application.Json)
                        setBody("""{"name":"srv","node_id":"$nodeId","network_id":"$netB","server_type":"VANILLA","memory_mb":512}""")
                    }
                    resp.status shouldBe HttpStatusCode.Forbidden
                }
            }

            test("PATCH server network_id requires network.view on the target network") {
                testApplication {
                    testApp { _ -> configureServersTest() }
                    val client = jsonClient()
                    val userId = createUser()
                    val nodeId = createNode()
                    val serverId = createServer(nodeId)
                    val netA = createNetwork("net-a")
                    val netB = createNetwork("net-b")
                    createGroupWithPermissions("Server Configurer", "server.configure")
                    assignGlobalGroup(userId, "Server Configurer")
                    createGroupWithPermissions("Scoped Network Viewer", "network.view")
                    assignNetworkGroup(userId, "Scoped Network Viewer", netA)
                    val resp = client.patch("/api/servers/$serverId") {
                        bearerAuth(tokenFor(userId))
                        contentType(ContentType.Application.Json)
                        setBody("""{"network_id":"$netB"}""")
                    }
                    resp.status shouldBe HttpStatusCode.Forbidden
                }
            }
        }

        context("POST /servers/import authorization") {
            test("returns 403 with server.create only and creates no server") {
                testApplication {
                    testApp { _ -> configureServersTest() }
                    val client = jsonClient()
                    val userId = createUser()
                    createGroupWithPermissions("Creator Only", "server.create")
                    assignGlobalGroup(userId, "Creator Only")
                    val nodeId = createNode()

                    val resp = client.post("/api/servers/import") {
                        bearerAuth(tokenFor(userId))
                        contentType(ContentType.Application.Json)
                        setBody(serverImportBody(nodeId))
                    }
                    resp.status shouldBe HttpStatusCode.Forbidden
                    transaction { Servers.selectAll().count() shouldBe 0L }
                }
            }

            test("returns 403 for expires_at without server.expires") {
                testApplication {
                    testApp { _ -> configureServersTest() }
                    val client = jsonClient()
                    val userId = createUser()
                    createGroupWithPermissions("Importer", "server.create", "server.configure")
                    assignGlobalGroup(userId, "Importer")
                    val nodeId = createNode()

                    val resp = client.post("/api/servers/import") {
                        bearerAuth(tokenFor(userId))
                        contentType(ContentType.Application.Json)
                        setBody(serverImportBody(nodeId, expiresAt = "2027-01-01T00:00:00Z"))
                    }
                    resp.status shouldBe HttpStatusCode.Forbidden
                    transaction { Servers.selectAll().count() shouldBe 0L }
                }
            }

            test("returns 403 for mods without server.mods") {
                testApplication {
                    testApp { _ -> configureServersTest() }
                    val client = jsonClient()
                    val userId = createUser()
                    createGroupWithPermissions("Importer", "server.create", "server.configure")
                    assignGlobalGroup(userId, "Importer")
                    val nodeId = createNode()

                    val resp = client.post("/api/servers/import") {
                        bearerAuth(tokenFor(userId))
                        contentType(ContentType.Application.Json)
                        setBody(serverImportBody(nodeId, mods = true))
                    }
                    resp.status shouldBe HttpStatusCode.Forbidden
                    transaction { Servers.selectAll().count() shouldBe 0L }
                }
            }

            test("returns 403 for backup_schedule without server.backup") {
                testApplication {
                    testApp { _ -> configureServersTest() }
                    val client = jsonClient()
                    val userId = createUser()
                    createGroupWithPermissions("Importer", "server.create", "server.configure")
                    assignGlobalGroup(userId, "Importer")
                    val nodeId = createNode()

                    val resp = client.post("/api/servers/import") {
                        bearerAuth(tokenFor(userId))
                        contentType(ContentType.Application.Json)
                        setBody(serverImportBody(nodeId, backupSchedule = "0 3 * * *"))
                    }
                    resp.status shouldBe HttpStatusCode.Forbidden
                    transaction { Servers.selectAll().count() shouldBe 0L }
                }
            }

            test("returns 403 for network_id without network.view on that network") {
                testApplication {
                    testApp { _ -> configureServersTest() }
                    val client = jsonClient()
                    val userId = createUser()
                    createGroupWithPermissions("Importer", "server.create", "server.configure")
                    assignGlobalGroup(userId, "Importer")
                    val nodeId = createNode()
                    val netId = createNetwork("private-net")

                    val resp = client.post("/api/servers/import") {
                        bearerAuth(tokenFor(userId))
                        contentType(ContentType.Application.Json)
                        setBody(serverImportBody(nodeId, networkId = netId))
                    }
                    resp.status shouldBe HttpStatusCode.Forbidden
                    transaction { Servers.selectAll().count() shouldBe 0L }
                }
            }

            test("returns 404 for nonexistent network_id and creates no server") {
                testApplication {
                    testApp { _ -> configureServersTest() }
                    val client = jsonClient()
                    val userId = createUser()
                    createGroupWithPermissions("Importer", "server.create", "server.configure", "network.view")
                    assignGlobalGroup(userId, "Importer")
                    val nodeId = createNode()

                    val resp = client.post("/api/servers/import") {
                        bearerAuth(tokenFor(userId))
                        contentType(ContentType.Application.Json)
                        setBody(serverImportBody(nodeId, networkId = Uuid.random()))
                    }
                    resp.status shouldBe HttpStatusCode.NotFound
                    transaction { Servers.selectAll().count() shouldBe 0L }
                }
            }

            test("returns 201 with required permissions and authorized network") {
                testApplication {
                    testApp { _ -> configureServersTest() }
                    val client = jsonClient()
                    val userId = createUser()
                    createGroupWithPermissions("Importer", "server.create", "server.configure")
                    assignGlobalGroup(userId, "Importer")
                    val nodeId = createNode()
                    val netId = createNetwork("allowed-net")
                    createGroupWithPermissions("Scoped Network Viewer", "network.view")
                    assignNetworkGroup(userId, "Scoped Network Viewer", netId)

                    val resp = client.post("/api/servers/import") {
                        bearerAuth(tokenFor(userId))
                        contentType(ContentType.Application.Json)
                        setBody(serverImportBody(nodeId, networkId = netId))
                    }
                    resp.status shouldBe HttpStatusCode.Created
                    val created = transaction {
                        Servers.selectAll()
                            .where { Servers.name eq "imported" }
                            .firstOrNull()
                    }
                    created shouldNotBe null
                }
            }
        }

        context("Bedrock NetherNet signalling configuration") {
            test("POST servers creates a server with Bedrock signalling enabled") {
                testApplication {
                    testApp { _ -> configureServersTest() }
                    val client = jsonClient()
                    val userId = createUser()
                    assignGlobalGroup(userId, "Super Admin")
                    val nodeId = createNode()

                    val resp = client.post("/api/servers") {
                        bearerAuth(tokenFor(userId))
                        contentType(ContentType.Application.Json)
                        setBody(
                            """{"name":"bedrock-srv","node_id":"$nodeId","server_type":"PAPER","memory_mb":1024,""" +
                                """"bedrock_enabled":true,"bedrock_signalling_port":19132}"""
                        )
                    }
                    resp.status shouldBe HttpStatusCode.Created
                    val body = resp.body<JsonObject>()
                    body["bedrock_enabled"]!!.jsonPrimitive.boolean shouldBe true
                    body["bedrock_signalling_port"]!!.jsonPrimitive.int shouldBe 19132
                    transaction {
                        val row = Servers.selectAll().where { Servers.name eq "bedrock-srv" }.first()
                        row[Servers.bedrockEnabled] shouldBe true
                        row[Servers.bedrockSignallingPort] shouldBe 19132
                    }
                }
            }

            test("POST servers rejects Bedrock enabled without a signalling port") {
                testApplication {
                    testApp { _ -> configureServersTest() }
                    val client = jsonClient()
                    val userId = createUser()
                    assignGlobalGroup(userId, "Super Admin")
                    val nodeId = createNode()

                    val resp = client.post("/api/servers") {
                        bearerAuth(tokenFor(userId))
                        contentType(ContentType.Application.Json)
                        setBody(
                            """{"name":"bedrock-bad","node_id":"$nodeId","server_type":"PAPER","memory_mb":1024,"bedrock_enabled":true}"""
                        )
                    }
                    resp.status shouldBe HttpStatusCode.UnprocessableEntity
                    transaction { Servers.selectAll().count() shouldBe 0L }
                }
            }

            test("POST servers rejects a signalling port equal to the Java listen port") {
                testApplication {
                    testApp { _ -> configureServersTest() }
                    val client = jsonClient()
                    val userId = createUser()
                    assignGlobalGroup(userId, "Super Admin")
                    val nodeId = createNode()

                    val resp = client.post("/api/servers") {
                        bearerAuth(tokenFor(userId))
                        contentType(ContentType.Application.Json)
                        setBody(
                            """{"name":"bedrock-clash","node_id":"$nodeId","server_type":"PAPER","memory_mb":1024,""" +
                                """"bedrock_enabled":true,"bedrock_signalling_port":25565}"""
                        )
                    }
                    resp.status shouldBe HttpStatusCode.UnprocessableEntity
                }
            }

            test("PATCH server enables, updates and disables Bedrock signalling") {
                testApplication {
                    testApp { _ -> configureServersTest() }
                    val client = jsonClient()
                    val userId = createUser()
                    assignGlobalGroup(userId, "Super Admin")
                    val nodeId = createNode()
                    val serverId = createServer(nodeId)

                    client.patch("/api/servers/$serverId") {
                        bearerAuth(tokenFor(userId))
                        contentType(ContentType.Application.Json)
                        setBody("""{"bedrock_enabled":true,"bedrock_signalling_port":19132}""")
                    }.status shouldBe HttpStatusCode.NoContent

                    client.get("/api/servers/$serverId") { bearerAuth(tokenFor(userId)) }.body<JsonObject>()
                        .let { body ->
                            body["bedrock_enabled"]!!.jsonPrimitive.boolean shouldBe true
                            body["bedrock_signalling_port"]!!.jsonPrimitive.int shouldBe 19132
                        }

                    client.patch("/api/servers/$serverId") {
                        bearerAuth(tokenFor(userId))
                        contentType(ContentType.Application.Json)
                        setBody("""{"bedrock_enabled":false}""")
                    }.status shouldBe HttpStatusCode.NoContent

                    client.get("/api/servers/$serverId") { bearerAuth(tokenFor(userId)) }.body<JsonObject>()
                        .let { body ->
                            body["bedrock_enabled"]!!.jsonPrimitive.boolean shouldBe false
                            body["bedrock_signalling_port"]!!.jsonPrimitive.content shouldBe "null"
                        }
                }
            }

            test("PATCH server rejects a signalling port colliding with a TCP extra port") {
                testApplication {
                    testApp { _ -> configureServersTest() }
                    val client = jsonClient()
                    val userId = createUser()
                    assignGlobalGroup(userId, "Super Admin")
                    val nodeId = createNode()
                    val serverId = createServer(nodeId)
                    repos.extraPortRepository.createExtraPort(
                        serverId = serverId,
                        nodeId = nodeId,
                        name = "Geyser",
                        containerPort = 19132,
                        hostPort = 19145,
                        protocol = "TCP"
                    )

                    val resp = client.patch("/api/servers/$serverId") {
                        bearerAuth(tokenFor(userId))
                        contentType(ContentType.Application.Json)
                        setBody("""{"bedrock_enabled":true,"bedrock_signalling_port":19132}""")
                    }
                    resp.status shouldBe HttpStatusCode.UnprocessableEntity
                }
            }

            test("export includes Bedrock fields") {
                testApplication {
                    testApp { _ -> configureServersTest() }
                    val client = jsonClient()
                    val userId = createUser()
                    assignGlobalGroup(userId, "Super Admin")
                    val nodeId = createNode()
                    val serverId = createServer(nodeId)
                    transaction {
                        Server.findById(serverId)?.let {
                            it.bedrockEnabled = true
                            it.bedrockSignallingPort = 19132
                        }
                    }

                    val body = client.get("/api/servers/$serverId/export") { bearerAuth(tokenFor(userId)) }
                        .body<JsonObject>()
                    body["bedrock_enabled"]!!.jsonPrimitive.boolean shouldBe true
                    body["bedrock_signalling_port"]!!.jsonPrimitive.int shouldBe 19132
                }
            }
        }
    })
