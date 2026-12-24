package io.craftpanel.master.service

import io.craftpanel.master.TestAgentGateway
import io.craftpanel.master.TestDatabase
import io.craftpanel.master.TestRepositories
import io.craftpanel.master.database.entity.Server
import io.craftpanel.master.database.schema.Nodes
import io.craftpanel.master.database.schema.ServerEnvVars
import io.craftpanel.master.database.schema.Servers
import io.craftpanel.master.domain.AgentEvent
import io.craftpanel.master.service.repo.impl.EnvVarsRepositoryImpl
import io.craftpanel.master.service.repo.impl.NodeRepositoryImpl
import io.craftpanel.master.service.repo.impl.ServerRepositoryImpl
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

class CloneDataServiceTest :
    FunSpec({

        lateinit var repos: TestRepositories
        lateinit var service: CloneDataService
        lateinit var gateway: TestAgentGateway
        lateinit var nodeId: Uuid
        lateinit var sourceId: Uuid
        lateinit var targetId: Uuid

        fun newService(
            sendResult: Boolean = false,
            scope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined),
            events: MutableSharedFlow<AgentEvent> = MutableSharedFlow(extraBufferCapacity = 32)
        ): CloneDataService {
            gateway = TestAgentGateway(agentEvents = events, sendResult = sendResult)
            return CloneDataService(
                cloneRepository = repos.cloneRepository,
                serverRepository = ServerRepositoryImpl(),
                nodeRepository = NodeRepositoryImpl(),
                envVarsRepository = EnvVarsRepositoryImpl(),
                portAllocator = PortAllocator(NodeRepositoryImpl(), repos.portRepository),
                gateway = gateway,
                scope = scope
            )
        }

        fun createServer(name: String): Uuid = transaction {
            Servers.insert {
                it[Servers.name] = name
                it[displayName] = name
                it[Servers.nodeId] = EntityID(nodeId, Nodes)
                it[hostPort] = if (name == "source") 30001 else 30002
                it[memoryMb] = 1024
                it[status] = "STOPPED"
                it[desiredStatus] = "STOPPED"
            }[Servers.id].let { id -> Uuid.parse(id.toString()) }
        }

        fun setLevel(serverId: Uuid, level: String) = transaction {
            ServerEnvVars.insert {
                it[ServerEnvVars.serverId] = EntityID(serverId, Servers)
                it[ServerEnvVars.key] = "LEVEL"
                it[ServerEnvVars.value] = level
            }
        }

        beforeEach {
            TestDatabase.initIfNeeded()
            TestDatabase.reset()
            repos = TestRepositories()
            nodeId = transaction {
                Nodes.insert {
                    it[hostname] = "node-1"
                    it[displayName] = "node-1"
                    it[publicIp] = "1.2.3.4"
                    it[privateIp] = "10.0.0.1"
                    it[tokenHash] = "a".repeat(64)
                    it[status] = "ACTIVE"
                    it[totalRamMb] = 8192
                    it[totalCpuMillicores] = 0
                    it[portRangeStart] = 30000
                    it[portRangeEnd] = 30100
                }[Nodes.id].let { id -> Uuid.parse(id.toString()) }
            }
            sourceId = createServer("source")
            targetId = createServer("target")
            service = newService()
        }

        // ── Selection / validation ────────────────────────────────────────────────

        test("all mode copies everything with no filters") {
            val selection = service.resolve(sourceId, CloneDataCopy(mode = "all"))

            selection.include shouldBe emptyList()
            selection.exclude shouldBe emptyList()
        }

        test("config mode excludes worlds, logs, crash reports and backups using LEVEL") {
            setLevel(sourceId, "survival")

            val selection = service.resolve(sourceId, CloneDataCopy(mode = "config"))

            selection.include shouldBe emptyList()
            selection.exclude shouldContain "/survival/"
            selection.exclude shouldContain "/survival_nether/"
            selection.exclude shouldContain "/survival_the_end/"
            selection.exclude shouldContain "/logs/"
            selection.exclude shouldContain "/crash-reports/"
            selection.exclude shouldContain "/backups/"
            selection.exclude shouldContain "*.log"
        }

        test("config mode defaults the world name to world") {
            val selection = service.resolve(sourceId, CloneDataCopy(mode = "config"))

            selection.exclude shouldContain "/world/"
        }

        test("custom includes become an allowlist") {
            val selection = service.resolve(
                sourceId,
                CloneDataCopy(mode = "custom", include = listOf("world/", "plugins/**"), exclude = listOf("*.log"))
            )

            selection.include shouldBe listOf("*/", "world/", "plugins/**")
            selection.exclude shouldBe listOf("*.log", "*")
        }

        test("custom excludes without includes are passed through unchanged") {
            val selection = service.resolve(
                sourceId,
                CloneDataCopy(mode = "custom", exclude = listOf("*.log"))
            )

            selection.include shouldBe emptyList()
            selection.exclude shouldBe listOf("*.log")
            selection.exclude shouldNotContain "*"
        }

        test("rejects an unknown mode") {
            shouldThrow<UnprocessableException> { service.resolve(sourceId, CloneDataCopy(mode = "everything")) }
        }

        test("rejects blank patterns") {
            shouldThrow<UnprocessableException> {
                service.resolve(sourceId, CloneDataCopy(mode = "custom", include = listOf(" ")))
            }
        }

        test("rejects parent-directory traversal") {
            shouldThrow<UnprocessableException> {
                service.resolve(sourceId, CloneDataCopy(mode = "custom", exclude = listOf("world/../../etc")))
            }
        }

        test("rejects too many patterns") {
            shouldThrow<UnprocessableException> {
                service.resolve(
                    sourceId,
                    CloneDataCopy(mode = "custom", include = List(51) { "file$it" })
                )
            }
        }

        test("rejects over-long patterns") {
            shouldThrow<UnprocessableException> {
                service.resolve(sourceId, CloneDataCopy(mode = "custom", include = listOf("x".repeat(201))))
            }
        }

        // ── Job lifecycle ─────────────────────────────────────────────────────────

        test("start creates a running job and blocks a second copy") {
            // A connected node lets the job suspend waiting for the rsync receiver, so the active
            // window is observable.
            service = newService(sendResult = true, scope = CoroutineScope(Dispatchers.Default))
            val job = service.start(targetId, sourceId, service.resolve(sourceId, CloneDataCopy(mode = "all")))

            job.status shouldBe "RUNNING"
            service.isCopying(targetId) shouldBe true
            shouldThrow<ConflictException> {
                service.start(targetId, sourceId, service.resolve(sourceId, CloneDataCopy(mode = "all")))
            }
            service.cancelFor(targetId)
        }

        test("a disconnected node fails the job cleanly and reports the error") {
            service.start(targetId, sourceId, service.resolve(sourceId, CloneDataCopy(mode = "all")))

            val status = service.statusFor(targetId)
            status.shouldNotBeNull()
            status.status shouldBe "FAILED"
            status.error shouldBe "Target node is not connected"
            service.isCopying(targetId) shouldBe false
        }

        test("retry re-runs the last job's stored selection") {
            service.start(targetId, sourceId, service.resolve(sourceId, CloneDataCopy(mode = "custom", exclude = listOf("*.log"))))

            val retried = service.retry(targetId)

            retried.status shouldBe "RUNNING"
            retried.mode shouldBe "custom"
            retried.excludePatterns shouldBe "*.log"
        }

        test("retry without a prior copy is not found") {
            shouldThrow<NotFoundException> { service.retry(targetId) }
        }

        test("cancel marks the active job failed and frees the server") {
            service = newService(sendResult = true, scope = CoroutineScope(Dispatchers.Default))
            service.start(targetId, sourceId, service.resolve(sourceId, CloneDataCopy(mode = "all")))
            service.isCopying(targetId) shouldBe true

            service.cancelFor(targetId)

            service.isCopying(targetId) shouldBe false
            service.statusFor(targetId)?.status shouldBe "FAILED"
        }

        test("retry rejects a server that is running") {
            service.start(targetId, sourceId, service.resolve(sourceId, CloneDataCopy(mode = "all")))
            transaction {
                Server.findById(targetId)?.let { it.status = "HEALTHY" }
            }
            shouldThrow<ConflictException> { service.retry(targetId) }
        }

        test("a connected transfer completes the job and removes the receiver") {
            runTest {
                val events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 32)
                service = newService(sendResult = true, scope = this, events = events)
                val job = service.start(targetId, sourceId, service.resolve(sourceId, CloneDataCopy(mode = "all")))
                launch {
                    delay(10.milliseconds)
                    events.emit(AgentEvent.RsyncReadyEvent(job.id.toString(), "pw"))
                    delay(10.milliseconds)
                    events.emit(AgentEvent.RsyncProgressEvent(job.id.toString(), false, 50, 1024, "copying"))
                    events.emit(AgentEvent.RsyncCompleteEvent(job.id.toString(), false, true, ""))
                }
                delay(100.milliseconds)

                service.statusFor(targetId)?.status shouldBe "COMPLETED"
                gateway.sent.any { it.second.hasRemoveContainer() } shouldBe true
                repos.portRepository.findUsedPortsOnNode(nodeId).shouldBeEmpty()
            }
        }

        test("cancelling an active transfer closes the receiver and releases its port") {
            runTest {
                val events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 32)
                service = newService(sendResult = true, scope = this, events = events)
                val job = service.start(targetId, sourceId, service.resolve(sourceId, CloneDataCopy(mode = "all")))
                launch {
                    delay(10.milliseconds)
                    events.emit(AgentEvent.RsyncReadyEvent(job.id.toString(), "pw"))
                }
                delay(50.milliseconds)

                service.cancelFor(targetId)
                delay(50.milliseconds)

                service.isCopying(targetId) shouldBe false
                service.statusFor(targetId)?.status shouldBe "FAILED"
                gateway.sent.any { it.second.hasRemoveContainer() } shouldBe true
                repos.portRepository.findUsedPortsOnNode(nodeId).shouldBeEmpty()
            }
        }
    })
