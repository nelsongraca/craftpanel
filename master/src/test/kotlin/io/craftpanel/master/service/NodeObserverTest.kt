package io.craftpanel.master.service

import io.craftpanel.master.TestDatabase
import io.craftpanel.master.TestRepositories
import io.craftpanel.master.database.schema.ContainerMetrics
import io.craftpanel.master.database.schema.Nodes
import io.craftpanel.master.database.schema.ServerStatusEvents
import io.craftpanel.master.database.schema.Servers
import io.craftpanel.master.domain.AgentEvent
import io.craftpanel.master.domain.ServerStatus
import io.craftpanel.master.service.repo.impl.AlertRepositoryImpl
import io.craftpanel.master.service.repo.impl.NodeRepositoryImpl
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

class NodeObserverTest :
    FunSpec({
        val repos = TestRepositories()
        val nodeRepository = NodeRepositoryImpl()
        val alertRepository = AlertRepositoryImpl()
        lateinit var serverId: Uuid

        beforeTest {
            TestDatabase.initIfNeeded()
            TestDatabase.reset()
            val nodeId = transaction {
                Nodes.insert {
                    it[Nodes.hostname] = "test-node"
                    it[Nodes.displayName] = "test-node"
                    it[Nodes.publicIp] = "1.2.3.4"
                    it[Nodes.privateIp] = "10.0.0.1"
                    it[Nodes.tokenHash] = "a".repeat(64)
                    it[Nodes.status] = "ACTIVE"
                    it[Nodes.totalRamMb] = 8192
                    it[Nodes.totalCpuMillicores] = 0
                    it[Nodes.portRangeStart] = 25565
                    it[Nodes.portRangeEnd] = 25600
                }[Nodes.id]
            }
            serverId = transaction {
                Servers.insert {
                    it[Servers.nodeId] = nodeId
                    it[Servers.name] = "test-server"
                    it[Servers.displayName] = "test-server"
                    it[Servers.serverType] = "VANILLA"
                    it[Servers.mcVersion] = "1.21.4"
                    it[Servers.itzgImageTag] = "latest"
                    it[Servers.hostPort] = 25565
                    it[Servers.memoryMb] = 1024
                    it[Servers.cpuLimitMillicores] = 0
                    it[Servers.status] = "HEALTHY"
                }[Servers.id].value
            }
        }

        fun dbStatus(): String = transaction {
            Servers.selectAll()
                .where { Servers.id eq serverId }
                .first()[Servers.status]
        }

        fun dbRestartPending(): Boolean = transaction {
            Servers.selectAll()
                .where { Servers.id eq serverId }
                .first()[Servers.restartPending]
        }

        fun setRestartPending(value: Boolean) = transaction {
            Servers.update({ Servers.id eq serverId }) { it[Servers.restartPending] = value }
        }

        fun dbSpecDelivered(): Boolean = transaction {
            Servers.selectAll()
                .where { Servers.id eq serverId }
                .first()[Servers.specDelivered]
        }

        fun setSpecDelivered(value: Boolean) = transaction {
            Servers.update({ Servers.id eq serverId }) { it[Servers.specDelivered] = value }
        }

        fun historyStatuses(): List<String> = transaction {
            ServerStatusEvents.selectAll()
                .where { ServerStatusEvents.serverId eq serverId }
                .orderBy(ServerStatusEvents.recordedAt)
                .map { it[ServerStatusEvents.status] }
        }

        fun observer(events: MutableSharedFlow<AgentEvent>, emit: suspend (AgentEvent) -> Unit = {}) = NodeObserver(
            agentEvents = events,
            emitAgentEvent = emit,
            serverRepository = repos.serverRepository,
            nodeRepository = nodeRepository,
            containerMetricsRepository = repos.containerMetricsRepository,
            backupRepository = repos.backupRepository,
            alertEvaluator = AlertEvaluator(alertRepository)
        )

        test("persists status from ServerStatusEvent") {
            runTest {
                val events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 16)
                val job = observer(events).start(this)
                delay(50.milliseconds)

                events.emit(AgentEvent.ServerStatusEvent(serverId.toString(), ServerStatus.UNHEALTHY))
                delay(50.milliseconds)

                dbStatus() shouldBe "UNHEALTHY"
                job.cancel()
            }
        }

        test("persists STOPPED from ServerStatusEvent") {
            runTest {
                val events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 16)
                val job = observer(events).start(this)
                delay(50.milliseconds)

                events.emit(AgentEvent.ServerStatusEvent(serverId.toString(), ServerStatus.STOPPED))
                delay(50.milliseconds)

                dbStatus() shouldBe "STOPPED"
                job.cancel()
            }
        }

        test("clears restart_pending on a STARTING transition") {
            runTest {
                setRestartPending(true)
                val events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 16)
                val job = observer(events).start(this)
                delay(50.milliseconds)

                events.emit(AgentEvent.ServerStatusEvent(serverId.toString(), ServerStatus.STARTING))
                delay(50.milliseconds)

                dbRestartPending() shouldBe false
                job.cancel()
            }
        }

        test("keeps restart_pending on STARTING when the spec was never delivered") {
            runTest {
                // An offline config save left the marker set but the spec unpushed; a STARTING that
                // used the stale spec must not clear the marker.
                setRestartPending(true)
                setSpecDelivered(false)
                val events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 16)
                val job = observer(events).start(this)
                delay(50.milliseconds)

                events.emit(AgentEvent.ServerStatusEvent(serverId.toString(), ServerStatus.STARTING))
                delay(50.milliseconds)

                dbRestartPending() shouldBe true
                job.cancel()
            }
        }

        test("clears restart_pending on STARTING once delivery is restored") {
            runTest {
                setRestartPending(true)
                setSpecDelivered(true)
                val events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 16)
                val job = observer(events).start(this)
                delay(50.milliseconds)

                events.emit(AgentEvent.ServerStatusEvent(serverId.toString(), ServerStatus.STARTING))
                delay(50.milliseconds)

                dbRestartPending() shouldBe false
                dbSpecDelivered() shouldBe true
                job.cancel()
            }
        }

        test("keeps restart_pending on a HEALTHY reaffirm (no STARTING)") {
            runTest {
                setRestartPending(true)
                val events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 16)
                val job = observer(events).start(this)
                delay(50.milliseconds)

                events.emit(AgentEvent.ServerStatusEvent(serverId.toString(), ServerStatus.HEALTHY))
                delay(50.milliseconds)

                dbRestartPending() shouldBe true
                job.cancel()
            }
        }

        // ── Status history ──────────────────────────────────────────────────

        test("records a history row on a genuine status transition") {
            runTest {
                val events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 16)
                val job = observer(events).start(this)
                delay(50.milliseconds)

                // Server seeded as HEALTHY → UNHEALTHY is a transition.
                events.emit(AgentEvent.ServerStatusEvent(serverId.toString(), ServerStatus.UNHEALTHY))
                delay(50.milliseconds)

                historyStatuses() shouldBe listOf("UNHEALTHY")
                job.cancel()
            }
        }

        test("does not record a history row when the status is reaffirmed") {
            runTest {
                val events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 16)
                val job = observer(events).start(this)
                delay(50.milliseconds)

                // Server is already HEALTHY — a reconnect reaffirm must not spam history.
                events.emit(AgentEvent.ServerStatusEvent(serverId.toString(), ServerStatus.HEALTHY))
                delay(50.milliseconds)

                historyStatuses() shouldBe emptyList()
                job.cancel()
            }
        }

        test("records every distinct transition in order") {
            runTest {
                val events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 16)
                val job = observer(events).start(this)
                delay(50.milliseconds)

                events.emit(AgentEvent.ServerStatusEvent(serverId.toString(), ServerStatus.STOPPED))
                delay(50.milliseconds)
                events.emit(AgentEvent.ServerStatusEvent(serverId.toString(), ServerStatus.STARTING))
                delay(50.milliseconds)
                events.emit(AgentEvent.ServerStatusEvent(serverId.toString(), ServerStatus.HEALTHY))
                delay(50.milliseconds)
                // A repeat of the last status again must not add a row.
                events.emit(AgentEvent.ServerStatusEvent(serverId.toString(), ServerStatus.HEALTHY))
                delay(50.milliseconds)

                historyStatuses() shouldBe listOf("STOPPED", "STARTING", "HEALTHY")
                job.cancel()
            }
        }

        // ── Crash-loop (server_health) alerts ───────────────────────────────

        test("a CRASH_LOOPED report fires the configured server_health alert") {
            runTest {
                alertRepository.createThreshold("SERVER", serverId, AlertEvaluator.SERVER_HEALTH_METRIC, null, "CRASH_LOOPED")
                val emitted = mutableListOf<AgentEvent>()
                val events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 16)
                val job = observer(events) { emitted += it }.start(this)
                delay(50.milliseconds)

                events.emit(AgentEvent.ServerStatusEvent(serverId.toString(), ServerStatus.CRASH_LOOPED))
                delay(50.milliseconds)

                val alert = emitted.filterIsInstance<AgentEvent.AlertFiredEvent>().single()
                alert.metric shouldBe AlertEvaluator.SERVER_HEALTH_METRIC
                alert.message shouldBe "Server $serverId: server_health = CRASH_LOOPED"
                alert.resolvedAt shouldBe null
                job.cancel()
            }
        }

        test("recovering from CRASH_LOOPED resolves the open alert") {
            runTest {
                alertRepository.createThreshold("SERVER", serverId, AlertEvaluator.SERVER_HEALTH_METRIC, null, "CRASH_LOOPED")
                val emitted = mutableListOf<AgentEvent>()
                val events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 16)
                val job = observer(events) { emitted += it }.start(this)
                delay(50.milliseconds)

                events.emit(AgentEvent.ServerStatusEvent(serverId.toString(), ServerStatus.CRASH_LOOPED))
                delay(50.milliseconds)
                events.emit(AgentEvent.ServerStatusEvent(serverId.toString(), ServerStatus.STARTING))
                delay(50.milliseconds)

                val resolved = emitted.filterIsInstance<AgentEvent.AlertFiredEvent>().last()
                resolved.resolvedAt shouldNotBe null
                job.cancel()
            }
        }

        // ── JVM metrics persistence ─────────────────────────────────────────

        test("persists JVM heap fields from ContainerMetricsEvent") {
            runTest {
                val events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 16)
                val job = observer(events).start(this)
                delay(50.milliseconds)

                events.emit(
                    AgentEvent.ContainerMetricsEvent(
                        serverId = serverId.toString(),
                        cpuPercent = 10.0,
                        ramUsedMb = 512,
                        netInBytes = 1,
                        netOutBytes = 2,
                        blockInBytes = 3,
                        blockOutBytes = 4,
                        recordedAt = kotlin.time.Clock.System.now(),
                        heapUsedBytes = 100_000_000,
                        heapMaxBytes = 4_000_000_000,
                        nonHeapUsedBytes = 50_000_000
                    )
                )
                delay(50.milliseconds)

                val row = transaction {
                    ContainerMetrics.selectAll()
                        .where { ContainerMetrics.serverId eq EntityID(serverId, Servers) }
                        .first()
                }
                row[ContainerMetrics.heapUsedBytes] shouldBe 100_000_000
                row[ContainerMetrics.heapMaxBytes] shouldBe 4_000_000_000
                row[ContainerMetrics.nonHeapUsedBytes] shouldBe 50_000_000
                job.cancel()
            }
        }

        test("persists null JVM fields when the event carried none") {
            runTest {
                val events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 16)
                val job = observer(events).start(this)
                delay(50.milliseconds)

                events.emit(
                    AgentEvent.ContainerMetricsEvent(
                        serverId = serverId.toString(),
                        cpuPercent = 10.0,
                        ramUsedMb = 512,
                        netInBytes = 1,
                        netOutBytes = 2,
                        blockInBytes = 3,
                        blockOutBytes = 4,
                        recordedAt = kotlin.time.Clock.System.now()
                    )
                )
                delay(50.milliseconds)

                val row = transaction {
                    ContainerMetrics.selectAll()
                        .where { ContainerMetrics.serverId eq EntityID(serverId, Servers) }
                        .first()
                }
                row[ContainerMetrics.heapUsedBytes] shouldBe null
                row[ContainerMetrics.heapMaxBytes] shouldBe null
                row[ContainerMetrics.nonHeapUsedBytes] shouldBe null
                job.cancel()
            }
        }
        // ── Data-directory size persistence ─────────────────────────────────

        test("persists the sampled data size and when it was taken") {
            runTest {
                val events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 16)
                val job = observer(events).start(this)
                delay(50.milliseconds)

                events.emit(
                    AgentEvent.ServerDiskUsageEvent(
                        serverId = serverId.toString(),
                        usedBytes = 5_000_000,
                        recordedAt = kotlin.time.Clock.System.now()
                    )
                )
                delay(50.milliseconds)

                val row = transaction {
                    Servers.selectAll()
                        .where { Servers.id eq serverId }
                        .first()
                }
                row[Servers.diskUsedBytes] shouldBe 5_000_000
                row[Servers.diskUsedAt] shouldNotBe null
                job.cancel()
            }
        }

        test("keeps the previous sample when the agent reports a negative size") {
            runTest {
                val events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 16)
                val job = observer(events).start(this)
                delay(50.milliseconds)

                events.emit(AgentEvent.ServerDiskUsageEvent(serverId.toString(), 1_000, kotlin.time.Clock.System.now()))
                delay(50.milliseconds)
                events.emit(AgentEvent.ServerDiskUsageEvent(serverId.toString(), -1, kotlin.time.Clock.System.now()))
                delay(50.milliseconds)

                val row = transaction {
                    Servers.selectAll()
                        .where { Servers.id eq serverId }
                        .first()
                }
                row[Servers.diskUsedBytes] shouldBe 1_000
                job.cancel()
            }
        }
    })
