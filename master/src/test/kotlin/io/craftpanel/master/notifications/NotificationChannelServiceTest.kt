package io.craftpanel.master.notifications

import io.craftpanel.master.TestDatabase
import io.craftpanel.master.auth.NotificationChannelAccessResolver
import io.craftpanel.master.auth.ScopeType
import io.craftpanel.master.crypto.SecretCipher
import io.craftpanel.master.database.schema.GroupPermissions
import io.craftpanel.master.database.schema.Groups
import io.craftpanel.master.database.schema.Nodes
import io.craftpanel.master.database.schema.ServerNetworks
import io.craftpanel.master.database.schema.Servers
import io.craftpanel.master.database.schema.UserGroupAssignments
import io.craftpanel.master.database.schema.Users
import io.craftpanel.master.service.EncryptedSettingValue
import io.craftpanel.master.service.ForbiddenException
import io.craftpanel.master.service.UnprocessableException
import io.craftpanel.master.service.repo.impl.AlertThresholdChannelRepositoryImpl
import io.craftpanel.master.service.repo.impl.NetworkRepositoryImpl
import io.craftpanel.master.service.repo.impl.NodeRepositoryImpl
import io.craftpanel.master.service.repo.impl.NotificationChannelRepositoryImpl
import io.craftpanel.master.service.repo.impl.ServerRepositoryImpl
import io.craftpanel.master.testAccessResolver
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

class NotificationChannelServiceTest :
    FunSpec({

        val channelRepository = NotificationChannelRepositoryImpl()
        val networkRepository = NetworkRepositoryImpl()
        val serverRepository = ServerRepositoryImpl()
        val nodeRepository = NodeRepositoryImpl()
        val thresholdChannelRepository = AlertThresholdChannelRepositoryImpl()
        val cipher = SecretCipher(ByteArray(32) { 7 })
        val httpClient = HttpClient(MockEngine) {
            engine {
                addHandler { respond("", HttpStatusCode.NoContent) }
            }
        }
        val sender = NotificationChannelSender(cipher, Json { encodeDefaults = true }, httpClient, retryDelaysMs = emptyList())
        val accessResolver = testAccessResolver()
        val service = NotificationChannelService(
            channelRepository = channelRepository,
            networkRepository = networkRepository,
            serverRepository = serverRepository,
            nodeRepository = nodeRepository,
            cipher = cipher,
            router = ThresholdChannelRouter(thresholdChannelRepository, channelRepository, sender),
            accessResolver = accessResolver,
            channelAccessResolver = NotificationChannelAccessResolver(accessResolver)
        )

        beforeTest {
            TestDatabase.initIfNeeded()
            TestDatabase.reset()
            accessResolver.invalidateAll()
        }

        fun createUser(email: String = "user-${Uuid.random()}@example.com"): Uuid = transaction {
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

        fun assignCustomGroup(userId: Uuid, permissions: List<String>, scopeType: String = "GLOBAL", scopeId: Uuid? = null) {
            val groupId = transaction {
                val id = Groups.insert {
                    it[Groups.name] = "custom-${Uuid.random()}"
                    it[Groups.isSystem] = false
                }[Groups.id]
                permissions.forEach { permission ->
                    GroupPermissions.insert {
                        it[GroupPermissions.groupId] = id
                        it[GroupPermissions.permission] = permission
                    }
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

        fun createNetwork(name: String): Uuid = transaction {
            ServerNetworks.insert { it[ServerNetworks.name] = name }[ServerNetworks.id].value
        }

        fun createNode(name: String = "node-${Uuid.random()}"): Uuid = transaction {
            Nodes.insert {
                it[Nodes.hostname] = name
                it[Nodes.displayName] = name
                it[Nodes.publicIp] = "1.2.3.4"
                it[Nodes.privateIp] = "10.0.0.1"
                it[Nodes.tokenHash] = "a".repeat(64)
                it[Nodes.status] = "ACTIVE"
            }[Nodes.id].value
        }

        fun createServer(nodeId: Uuid, networkId: Uuid?, name: String = "server-${Uuid.random()}"): Uuid = transaction {
            Servers.insert {
                it[Servers.nodeId] = nodeId
                it[Servers.networkId] = networkId
                it[Servers.name] = name
                it[Servers.displayName] = name
                it[Servers.hostPort] = 25565
                it[Servers.memoryMb] = 1024
            }[Servers.id].value
        }

        fun scope(type: NotificationChannelScopeType, id: Uuid? = null) = NotificationChannelScopeRequest(type, id?.toString())

        fun createRequest(
            name: String = "channel-${Uuid.random()}",
            type: NotificationChannelType = NotificationChannelType.GENERIC,
            scopes: List<NotificationChannelScopeRequest>,
            url: String = "https://example.test/hook"
        ) = CreateNotificationChannelRequest(
            type = type,
            name = name,
            url = url,
            scopes = scopes
        )

        test("a network-scoped admin can create and manage only that network's channel") {
            val networkA = createNetwork("net-a")
            val networkB = createNetwork("net-b")
            val node = createNode()
            createServer(node, networkA, "alpha")
            val adminA = createUser()
            assignGroup(adminA, "Server Admin", "NETWORK", networkA)
            val adminB = createUser()
            assignGroup(adminB, "Server Admin", "NETWORK", networkB)

            val created = service.create(adminA, createRequest(scopes = listOf(scope(NotificationChannelScopeType.NETWORK, networkA))))
            created.scopes.single().type shouldBe NotificationChannelScopeType.NETWORK
            created.canManage shouldBe true

            service.listManageable(adminA).size shouldBe 1
            service.listManageable(adminB).size shouldBe 0
            shouldThrow<ForbiddenException> {
                service.update(adminB, Uuid.parse(created.id), UpdateNotificationChannelRequest(name = "nope"))
            }
        }

        test("a server-scoped admin cannot create a network or all-servers channel") {
            val network = createNetwork("net")
            val node = createNode()
            val server = createServer(node, network)
            val admin = createUser()
            assignGroup(admin, "Server Admin", "SERVER", server)

            service.create(admin, createRequest(scopes = listOf(scope(NotificationChannelScopeType.SERVER, server))))

            shouldThrow<ForbiddenException> {
                service.create(admin, createRequest(scopes = listOf(scope(NotificationChannelScopeType.NETWORK, network))))
            }
            shouldThrow<ForbiddenException> {
                service.create(admin, createRequest(scopes = listOf(scope(NotificationChannelScopeType.ALL_SERVERS))))
            }
        }

        test("a global server admin can create all-servers and specific scopes") {
            val network = createNetwork("net")
            val node = createNode()
            val server = createServer(node, network)
            val admin = createUser()
            assignGroup(admin, "Server Admin")

            val created = service.create(admin, createRequest(scopes = listOf(scope(NotificationChannelScopeType.ALL_SERVERS))))
            created.canManage shouldBe true
            service.create(admin, createRequest(scopes = listOf(scope(NotificationChannelScopeType.SERVER, server))))

            shouldThrow<UnprocessableException> {
                service.create(
                    admin,
                    createRequest(scopes = listOf(scope(NotificationChannelScopeType.ALL_SERVERS), scope(NotificationChannelScopeType.NETWORK, network)))
                )
            }
        }

        test("node scopes require node.notifications") {
            val node = createNode()
            val serverAdmin = createUser()
            assignGroup(serverAdmin, "Server Admin")
            shouldThrow<ForbiddenException> {
                service.create(serverAdmin, createRequest(scopes = listOf(scope(NotificationChannelScopeType.ALL_NODES))))
            }

            val nodeUser = createUser()
            assignCustomGroup(nodeUser, listOf("node.notifications"))
            val created = service.create(nodeUser, createRequest(scopes = listOf(scope(NotificationChannelScopeType.NODE, node))))
            created.canManage shouldBe true
        }

        test("channel secrets are encrypted and masked") {
            val network = createNetwork("net")
            val admin = createUser()
            assignGroup(admin, "Server Admin")
            val created = service.create(
                admin,
                CreateNotificationChannelRequest(
                    type = NotificationChannelType.DISCORD,
                    name = "discord",
                    secret = "https://discord.com/api/webhooks/123/secret-token",
                    scopes = listOf(scope(NotificationChannelScopeType.NETWORK, network))
                )
            )
            created.url shouldBe "https://discord.com"
            created.hasSecret shouldBe true
            val stored = channelRepository.findById(Uuid.parse(created.id))!!.secretEncrypted!!
            stored shouldStartWith "enc:v1:"
        }

        test("duplicate names are rejected globally") {
            val network = createNetwork("net")
            val admin = createUser()
            assignGroup(admin, "Server Admin")
            service.create(admin, createRequest(name = "Ops", scopes = listOf(scope(NotificationChannelScopeType.NETWORK, network))))
            shouldThrow<io.craftpanel.master.service.ConflictException> {
                service.create(admin, createRequest(name = "ops", scopes = listOf(scope(NotificationChannelScopeType.NETWORK, network))))
            }
        }

        test("a channel needs at least one scope") {
            val admin = createUser()
            assignGroup(admin, "Server Admin")
            shouldThrow<UnprocessableException> {
                service.create(admin, createRequest(scopes = emptyList()))
            }
        }

        test("attachable channels respect threshold scope") {
            val network = createNetwork("net")
            val node = createNode()
            val server = createServer(node, network)
            val admin = createUser()
            assignGroup(admin, "Server Admin")
            val allServers = service.create(admin, createRequest(name = "all", scopes = listOf(scope(NotificationChannelScopeType.ALL_SERVERS))))
            val networkChannel = service.create(admin, createRequest(name = "net", scopes = listOf(scope(NotificationChannelScopeType.NETWORK, network))))
            val serverChannel = service.create(admin, createRequest(name = "srv", scopes = listOf(scope(NotificationChannelScopeType.SERVER, server))))

            val nodeUser = createUser()
            assignCustomGroup(nodeUser, listOf("node.alerts", "node.notifications"))
            val allNodes = service.create(nodeUser, createRequest(name = "all-nodes", scopes = listOf(scope(NotificationChannelScopeType.ALL_NODES))))
            val nodeChannel = service.create(nodeUser, createRequest(name = "node", scopes = listOf(scope(NotificationChannelScopeType.NODE, node))))

            service.listAttachable(admin, ScopeType.SERVER, server).map { it.id } shouldContainExactlyInAnyOrder listOf(allServers.id, networkChannel.id, serverChannel.id)
            service.listAttachable(nodeUser, ScopeType.NODE, node).map { it.id } shouldContainExactlyInAnyOrder listOf(allNodes.id, nodeChannel.id)

            val viewer = createUser()
            assignGroup(viewer, "Viewer", "SERVER", server)
            shouldThrow<ForbiddenException> { service.listAttachable(viewer, ScopeType.SERVER, server) }
        }

        test("listAttachable omits channels the caller cannot manage") {
            val network = createNetwork("net")
            val node = createNode()
            val serverA = createServer(node, network, "alpha")
            val admin = createUser()
            assignGroup(admin, "Server Admin")
            service.create(admin, createRequest(name = "broad", scopes = listOf(scope(NotificationChannelScopeType.ALL_SERVERS))))
            val own = service.create(admin, createRequest(name = "own", scopes = listOf(scope(NotificationChannelScopeType.SERVER, serverA))))

            val partial = createUser()
            assignCustomGroup(partial, listOf("server.alerts"))
            assignCustomGroup(partial, listOf("server.notifications"), "SERVER", serverA)
            val emptyAccess = createUser()
            assignCustomGroup(emptyAccess, listOf("server.alerts"))

            service.listAttachable(partial, ScopeType.SERVER, serverA).map { it.id } shouldContainExactlyInAnyOrder listOf(own.id)
            service.listAttachable(emptyAccess, ScopeType.SERVER, serverA) shouldBe emptyList()
        }

        test("network scopes cover only servers in that network and disabled channels are excluded") {
            val networkA = createNetwork("net-a")
            val networkB = createNetwork("net-b")
            val node = createNode()
            val serverA = createServer(node, networkA)
            val serverB = createServer(node, networkB)
            val admin = createUser()
            assignGroup(admin, "Server Admin")
            val channelA = service.create(admin, createRequest(name = "net-a", scopes = listOf(scope(NotificationChannelScopeType.NETWORK, networkA))))
            val channelB = service.create(admin, createRequest(name = "net-b", scopes = listOf(scope(NotificationChannelScopeType.NETWORK, networkB))))
            val channelServer = service.create(
                admin,
                createRequest(name = "srv-a", scopes = listOf(scope(NotificationChannelScopeType.SERVER, serverA)))
            )
            service.update(admin, Uuid.parse(channelServer.id), UpdateNotificationChannelRequest(enabled = false))

            service.listAttachable(admin, ScopeType.SERVER, serverA).map { it.id } shouldContainExactlyInAnyOrder listOf(channelA.id)
            service.listAttachable(admin, ScopeType.SERVER, serverB).map { it.id } shouldContainExactlyInAnyOrder listOf(channelB.id)
        }

        test("updating a discord channel replaces the webhook URL secret and rejects clearing it") {
            val network = createNetwork("net")
            val admin = createUser()
            assignGroup(admin, "Server Admin")
            val created = service.create(
                admin,
                CreateNotificationChannelRequest(
                    type = NotificationChannelType.DISCORD,
                    name = "discord",
                    secret = "https://discord.com/api/webhooks/1/old-token",
                    scopes = listOf(scope(NotificationChannelScopeType.NETWORK, network))
                )
            )
            val id = Uuid.parse(created.id)
            val newSecret = "https://discord.com/api/webhooks/2/new-token"

            val updated = service.update(admin, id, UpdateNotificationChannelRequest(secret = newSecret))
            updated.url shouldBe "https://discord.com"
            updated.hasSecret shouldBe true
            val stored = channelRepository.findById(id)!!.secretEncrypted!!
            EncryptedSettingValue.decrypt(cipher, stored) shouldBe newSecret

            val kept = service.update(admin, id, UpdateNotificationChannelRequest(name = "renamed"))
            kept.name shouldBe "renamed"
            EncryptedSettingValue.decrypt(cipher, channelRepository.findById(id)!!.secretEncrypted!!) shouldBe newSecret

            shouldThrow<UnprocessableException> {
                service.update(admin, id, UpdateNotificationChannelRequest(clearSecret = true))
            }
        }

        test("ntfy channels require a valid topic on create and update") {
            val network = createNetwork("net")
            val admin = createUser()
            assignGroup(admin, "Server Admin")
            shouldThrow<UnprocessableException> {
                service.create(
                    admin,
                    CreateNotificationChannelRequest(
                        type = NotificationChannelType.NTFY,
                        name = "ntfy",
                        config = NotificationChannelConfig(),
                        scopes = listOf(scope(NotificationChannelScopeType.NETWORK, network))
                    )
                )
            }
            val created = service.create(
                admin,
                CreateNotificationChannelRequest(
                    type = NotificationChannelType.NTFY,
                    name = "ntfy",
                    config = NotificationChannelConfig(topic = " ops "),
                    scopes = listOf(scope(NotificationChannelScopeType.NETWORK, network))
                )
            )
            created.url shouldBe "https://ntfy.sh"
            created.config.topic shouldBe "ops"

            val id = Uuid.parse(created.id)
            shouldThrow<UnprocessableException> {
                service.update(admin, id, UpdateNotificationChannelRequest(config = NotificationChannelConfig(topic = "bad topic")))
            }
            val updated = service.update(admin, id, UpdateNotificationChannelRequest(config = NotificationChannelConfig(topic = "alerts")))
            updated.config.topic shouldBe "alerts"
        }
    })
