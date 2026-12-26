package io.craftpanel.master.grpc

import io.craftpanel.master.TestDatabase
import io.craftpanel.master.TestRepositories
import io.craftpanel.master.auth.SettingsRateLimiter
import io.craftpanel.master.createTestControlServiceImpl
import io.craftpanel.master.createTestNodeRegistrationService
import io.craftpanel.master.database.schema.Nodes
import io.craftpanel.master.database.schema.Servers
import io.craftpanel.master.domain.AgentEvent
import io.craftpanel.master.domain.NodeHealth
import io.craftpanel.master.grpc.handlers.*
import io.craftpanel.master.service.AgentRuntimeSettingsService
import io.craftpanel.master.service.NodeStateReconciler
import io.craftpanel.master.service.RouterStatusStore
import io.craftpanel.master.service.SettingsProvider
import io.craftpanel.master.service.repo.impl.NodeRepositoryImpl
import io.craftpanel.master.service.repo.impl.SettingsRepositoryImpl
import io.craftpanel.proto.*
import io.grpc.Status
import io.grpc.StatusException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

class ControlServiceImplTest :
    FunSpec({
        val repos = TestRepositories()
        val nodeRepository = NodeRepositoryImpl()
        val registrationService = createTestNodeRegistrationService(nodeRepository = nodeRepository)
        val reconciler = NodeStateReconciler(nodeRepository)
        val agentEvents = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 1024)
        val dataOpContext = DataOpContext(ConcurrentHashMap(), ConcurrentHashMap())
        val nodeStateHandler = NodeStateHandler(agentEvents, reconciler, pushDesiredStates = {})
        val nodeMetricsHandler = NodeMetricsHandler(agentEvents, reconciler)
        val containerMetricsHandler = ContainerMetricsHandler(agentEvents)
        val serverStatusHandler = ServerStatusHandler(agentEvents)
        val playerUpdateHandler = PlayerUpdateHandler(agentEvents)
        val serverDiskUsageHandler = ServerDiskUsageHandler(agentEvents)
        val backupHandler = BackupHandler(agentEvents)
        val migrationHandler = MigrationHandler(agentEvents)
        val dataOpResponseHandler = DataOpResponseHandler(dataOpContext)
        val registry = AgentRegistry(agentEvents, repos.serverRepository, repos.backupRepository)
        val service = ControlServiceImpl(
            nodeStateReconciler = reconciler,
            nodeRegistrationService = registrationService,
            registry = registry,
            dataOpContext = dataOpContext,
            nodeStateHandler = nodeStateHandler,
            nodeMetricsHandler = nodeMetricsHandler,
            containerMetricsHandler = containerMetricsHandler,
            serverStatusHandler = serverStatusHandler,
            playerUpdateHandler = playerUpdateHandler,
            serverDiskUsageHandler = serverDiskUsageHandler,
            backupHandler = backupHandler,
            migrationHandler = migrationHandler,
            dataOpResponseHandler = dataOpResponseHandler,
            routerStatusHandler = RouterStatusHandler(RouterStatusStore()),
            agentRuntimeSettingsService = AgentRuntimeSettingsService(
                SettingsProvider(SettingsRepositoryImpl()),
                nodeRepository,
                registry
            )
        )

        beforeTest {
            TestDatabase.initIfNeeded()
            TestDatabase.reset()
        }

        // -------------------------------------------------------------------------
        // helpers
        // -------------------------------------------------------------------------

        val rawKeys = ConcurrentHashMap<Uuid, String>()

        fun createNode(status: String = "ACTIVE", health: String = "HEALTHY", rawKey: String = registrationService.mintKey()): Uuid {
            val nodeId = transaction {
                Nodes.insert {
                    it[Nodes.hostname] = "test-node-${Uuid.random()}"
                    it[Nodes.displayName] = "Test Node"
                    it[Nodes.publicIp] = "1.2.3.4"
                    it[Nodes.privateIp] = "10.0.0.1"
                    it[Nodes.tokenHash] = registrationService.hashKey(rawKey)
                    it[Nodes.status] = status
                    it[Nodes.health] = health
                }[Nodes.id].let { Uuid.parse(it.toString()) }
            }
            rawKeys[nodeId] = rawKey
            return nodeId
        }

        fun nodeKey(nodeId: Uuid): String = rawKeys.getValue(nodeId)

        fun createServer(nodeId: Uuid, status: String = "STOPPED"): Uuid = transaction {
            Servers.insert {
                it[Servers.nodeId] = nodeId
                it[Servers.name] = "srv-${Uuid.random()}"
                it[Servers.hostPort] = 25565
                it[Servers.memoryMb] = 1024
                it[Servers.status] = status
            }[Servers.id].let { Uuid.parse(it.toString()) }
        }

        fun serverStatus(serverId: Uuid): String = transaction {
            Servers.selectAll()
                .where { Servers.id eq serverId }
                .first()[Servers.status]
        }

        // -------------------------------------------------------------------------
        // registerNode — unauthenticated attempts are rate limited
        // -------------------------------------------------------------------------

        test("registerNode is rate limited and over-limit attempts create no node") {
            runBlocking {
                val rateLimitNodeRepository = NodeRepositoryImpl()
                val limitedService = createTestControlServiceImpl(
                    nodeStateReconciler = NodeStateReconciler(rateLimitNodeRepository),
                    nodeRepository = rateLimitNodeRepository,
                    registerNodeLimiter = SettingsRateLimiter(
                        limitProvider = { 1 },
                        refillPeriod = 1.minutes,
                        clock = { 1_000L }
                    )
                )
                val request = registerNodeRequest {
                    bootstrapToken = "test-token"
                    metadata = nodeMetadata { hostname = "rate-limited-node" }
                }

                val first = limitedService.registerNode(request)
                (first.nodeKey.isNotBlank()) shouldBe true
                transaction { Nodes.selectAll().count() } shouldBe 1L

                val ex = shouldThrow<StatusException> { limitedService.registerNode(request) }
                ex.status.code shouldBe Status.Code.RESOURCE_EXHAUSTED
                ex.status.description shouldBe "Too many node registration attempts"
                transaction { Nodes.selectAll().count() } shouldBe 1L
            }
        }

        // -------------------------------------------------------------------------
        // control stream — PENDING node should not emit ACTIVE to agentEvents
        // -------------------------------------------------------------------------

        test("control stream does not emit ACTIVE to nodeStatusFlow for PENDING node") {
            runBlocking {
                val nodeId = createNode(status = "PENDING")

                val agentMessages = flow {
                    emit(
                        agentMessage {
                            this.nodeId = nodeId.toString()
                            this.nodeKey = nodeKey(nodeId)
                            nodeState = nodeStateSnapshot { }
                        }
                    )
                }

                val ex = shouldThrow<io.grpc.StatusException> {
                    service.control(agentMessages)
                        .collect { }
                }
                ex.status.code shouldBe io.grpc.Status.Code.PERMISSION_DENIED
                (ex.status.description?.contains("pending admin approval") == true) shouldBe true
            }
        }

        test("control stream emits HEALTHY to nodeStatusFlow for ACTIVE node when router is running") {
            runBlocking {
                val nodeId = createNode(status = "ACTIVE")
                val emitted = mutableListOf<AgentEvent.NodeStatusEvent>()

                val collectJob = launch {
                    registry.agentEvents.filterIsInstance<AgentEvent.NodeStatusEvent>()
                        .collect { emitted.add(it) }
                }

                val agentMessages = flow {
                    emit(
                        agentMessage {
                            this.nodeId = nodeId.toString()
                            this.nodeKey = nodeKey(nodeId)
                            nodeState = nodeStateSnapshot { routerRunning = true }
                        }
                    )
                }

                service.control(agentMessages)
                    .collect { }

                delay(100.milliseconds)
                collectJob.cancel()

                (emitted.any { it.nodeId == nodeId.toString() && it.health == NodeHealth.HEALTHY }) shouldBe true
            }
        }

        test("control stream emits DEGRADED to nodeStatusFlow for ACTIVE node when router is not running") {
            runBlocking {
                val nodeId = createNode(status = "ACTIVE")
                val emitted = mutableListOf<AgentEvent.NodeStatusEvent>()

                val collectJob = launch {
                    registry.agentEvents.filterIsInstance<AgentEvent.NodeStatusEvent>()
                        .collect { emitted.add(it) }
                }

                val agentMessages = flow {
                    emit(
                        agentMessage {
                            this.nodeId = nodeId.toString()
                            this.nodeKey = nodeKey(nodeId)
                            nodeState = nodeStateSnapshot { routerRunning = false }
                        }
                    )
                }

                service.control(agentMessages)
                    .collect { }

                delay(100.milliseconds)
                collectJob.cancel()

                (emitted.any { it.nodeId == nodeId.toString() && it.health == NodeHealth.DEGRADED }) shouldBe true
            }
        }

        test("control stream emits HEALTHY to nodeStatusFlow for UNREACHABLE node on reconnect") {
            runBlocking {
                val nodeId = createNode(status = "ACTIVE", health = "UNREACHABLE")
                val emitted = mutableListOf<AgentEvent.NodeStatusEvent>()

                val collectJob = launch {
                    registry.agentEvents.filterIsInstance<AgentEvent.NodeStatusEvent>()
                        .collect { emitted.add(it) }
                }

                val agentMessages = flow {
                    emit(
                        agentMessage {
                            this.nodeId = nodeId.toString()
                            this.nodeKey = nodeKey(nodeId)
                            nodeState = nodeStateSnapshot { routerRunning = true }
                        }
                    )
                }

                service.control(agentMessages)
                    .collect { }

                delay(100.milliseconds)
                collectJob.cancel()

                (emitted.any { it.nodeId == nodeId.toString() && it.health == NodeHealth.HEALTHY }) shouldBe true
            }
        }

        // -------------------------------------------------------------------------
        // control stream — node key authentication and stream identity pinning
        // -------------------------------------------------------------------------

        test("control stream rejects a missing node_key with UNAUTHENTICATED") {
            runBlocking {
                val nodeId = createNode(status = "ACTIVE")

                val agentMessages = flow {
                    emit(
                        agentMessage {
                            this.nodeId = nodeId.toString()
                            nodeState = nodeStateSnapshot { }
                        }
                    )
                }

                val ex = shouldThrow<io.grpc.StatusException> {
                    service.control(agentMessages).collect { }
                }
                ex.status.code shouldBe io.grpc.Status.Code.UNAUTHENTICATED
                registry.isConnected(nodeId.toString()) shouldBe false
            }
        }

        test("control stream rejects a wrong node_key with UNAUTHENTICATED and emits no events") {
            runBlocking {
                val nodeId = createNode(status = "ACTIVE")
                val emitted = mutableListOf<AgentEvent.NodeStatusEvent>()
                val collectJob = launch {
                    registry.agentEvents.filterIsInstance<AgentEvent.NodeStatusEvent>()
                        .collect { emitted.add(it) }
                }

                val agentMessages = flow {
                    emit(
                        agentMessage {
                            this.nodeId = nodeId.toString()
                            nodeKey = "wrong-key"
                            nodeState = nodeStateSnapshot { }
                        }
                    )
                }

                val ex = shouldThrow<io.grpc.StatusException> {
                    service.control(agentMessages).collect { }
                }
                delay(100.milliseconds)
                collectJob.cancel()

                ex.status.code shouldBe io.grpc.Status.Code.UNAUTHENTICATED
                registry.isConnected(nodeId.toString()) shouldBe false
                emitted.isEmpty() shouldBe true
            }
        }

        test("control stream rejects an active node key paired with another node's node_id") {
            runBlocking {
                val first = createNode(status = "ACTIVE")
                val second = createNode(status = "ACTIVE")

                val agentMessages = flow {
                    emit(
                        agentMessage {
                            nodeId = second.toString()
                            nodeKey = nodeKey(first)
                            nodeState = nodeStateSnapshot { }
                        }
                    )
                }

                val ex = shouldThrow<io.grpc.StatusException> {
                    service.control(agentMessages).collect { }
                }
                ex.status.code shouldBe io.grpc.Status.Code.UNAUTHENTICATED
                registry.isConnected(first.toString()) shouldBe false
                registry.isConnected(second.toString()) shouldBe false
            }
        }

        test("control stream rejects a later message with a different node_id") {
            runBlocking {
                val nodeId = createNode(status = "ACTIVE")
                val otherNodeId = createNode(status = "ACTIVE")

                val agentMessages = flow {
                    emit(
                        agentMessage {
                            this.nodeId = nodeId.toString()
                            this.nodeKey = nodeKey(nodeId)
                            nodeState = nodeStateSnapshot { }
                        }
                    )
                    emit(
                        agentMessage {
                            this.nodeId = otherNodeId.toString()
                            nodeState = nodeStateSnapshot { }
                        }
                    )
                }

                val ex = shouldThrow<io.grpc.StatusException> {
                    service.control(agentMessages).collect { }
                }
                ex.status.code shouldBe io.grpc.Status.Code.PERMISSION_DENIED
                ex.status.description shouldBe "Node identity mismatch"
            }
        }

        // -------------------------------------------------------------------------
        // buildRebuildSymlinksCommand — carries the data-dir override
        // -------------------------------------------------------------------------

        test("buildRebuildSymlinksCommand includes each server's data_dir_name") {
            val nodeId = createNode(status = "ACTIVE")
            val withOverride = createServer(nodeId)
            val withoutOverride = createServer(nodeId)
            transaction {
                Servers.update({ Servers.id eq withOverride }) { it[Servers.dataDirName] = "survival" }
            }

            val msg = registry.buildRebuildSymlinksCommand(nodeId)
            msg.rebuildSymlinks.serversList
                .associate { it.serverId to it.dataDirName }
                .let { entries ->
                    entries[withOverride.toString()] shouldBe "survival"
                    entries[withoutOverride.toString()] shouldBe ""
                }
        }
    })
