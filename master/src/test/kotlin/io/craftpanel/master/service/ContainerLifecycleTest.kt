package io.craftpanel.master.service

import io.craftpanel.master.*
import io.craftpanel.master.database.schema.Nodes
import io.craftpanel.master.database.schema.Servers
import io.craftpanel.master.domain.AgentEvent
import io.craftpanel.master.domain.DesiredStatus
import io.craftpanel.master.domain.ServerStatus
import io.craftpanel.master.domain.ServerType
import io.craftpanel.master.service.repo.ServerView
import io.craftpanel.master.util.toUtcString
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

class ContainerLifecycleTest :
    FunSpec({
        val repos = TestRepositories()
        val events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 16)
        lateinit var nodeId: Uuid
        lateinit var serverId: Uuid
        lateinit var gateway: TestAgentGateway

        beforeTest {
            TestDatabase.initIfNeeded()
            TestDatabase.reset()
            gateway = TestAgentGateway(agentEvents = events)
            nodeId = transaction {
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
                }[Nodes.id].let { Uuid.parse(it.toString()) }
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
                    it[Servers.status] = "STOPPED"
                }[Servers.id].let { Uuid.parse(it.toString()) }
            }
        }

        fun serverRow(id: Uuid = serverId): ServerView = transaction {
            Servers.selectAll()
                .where { Servers.id eq id }
                .first()
                .let { r ->
                    ServerView(
                        id = r[Servers.id].value,
                        name = r[Servers.name],
                        displayName = r[Servers.displayName],
                        description = r[Servers.description],
                        nodeId = r[Servers.nodeId].value,
                        networkId = r[Servers.networkId]?.value,
                        serverType = ServerType.fromDb(r[Servers.serverType]),
                        mcVersion = r[Servers.mcVersion],
                        status = r[Servers.status],
                        hostPort = r[Servers.hostPort],
                        memoryMb = r[Servers.memoryMb],
                        cpuLimitMillicores = r[Servers.cpuLimitMillicores],
                        exposedExternally = r[Servers.exposedExternally],
                        publicSubdomain = r[Servers.publicSubdomain],
                        dnsRecordId = r[Servers.dnsRecordId],
                        dnsRecordName = r[Servers.dnsRecordName],
                        customHostname = r[Servers.customHostname],
                        configMode = r[Servers.configMode],
                        stopCommand = r[Servers.stopCommand],
                        itzgImageTag = r[Servers.itzgImageTag],
                        desiredStatus = r[Servers.desiredStatus],
                        backupSchedule = r[Servers.backupSchedule],
                        backupMaxCount = r[Servers.backupMaxCount],
                        backupScheduleLastFired = r[Servers.backupScheduleLastFired]?.toString(),
                        customServerJar = r[Servers.customServerJar],
                        containerListenPort = r[Servers.containerListenPort],
                        containerProtocol = r[Servers.containerProtocol],
                        disableHealthcheck = r[Servers.disableHealthcheck],
                        forceRedownload = r[Servers.forceRedownload],
                        jvmMetricsEnabled = r[Servers.jvmMetricsEnabled],
                        dataDirName = r[Servers.dataDirName],
                        lastPlayerCount = r[Servers.lastPlayerCount],
                        lastPlayerNames = r[Servers.lastPlayerNames],
                        lastPlayerUpdate = r[Servers.lastPlayerUpdate]?.toString(),
                        lastSeenAt = r[Servers.lastSeenAt]?.toString(),
                        createdAt = r[Servers.createdAt].toUtcString(),
                        updatedAt = r[Servers.updatedAt].toString()
                    )
                }
        }

        fun lifecycle(startTimeout: kotlin.time.Duration = 2.seconds, stopTimeout: kotlin.time.Duration = 2.seconds, removeTimeout: kotlin.time.Duration = 2.seconds, gw: TestAgentGateway = gateway) =
            testContainerLifecycle(
                repos = repos,
                gateway = gw,
                specSync = testServerSpecSync(repos, gw),
                startTimeout = startTimeout,
                stopTimeout = stopTimeout,
                removeTimeout = removeTimeout
            )

        fun delivered(): Boolean = transaction {
            Servers.selectAll().where { Servers.id eq serverId }.first()[Servers.specDelivered]
        }

        test("sendRemove - sends RemoveContainerCommand") {
            val server = serverRow()
            val ok = lifecycle().sendRemove(server, nodeId.toString())
            ok shouldBe true
            gateway.sent.size shouldBe 1
            gateway.sent[0].second.hasRemoveContainer() shouldBe true
        }

        // ── await-based start/stop/remove ──────────────────────────────────────

        test("start - waits for HEALTHY, sets desired_status and records spec delivery") {
            val server = serverRow()
            val lc = lifecycle()
            launch {
                delay(50.milliseconds)
                events.emit(AgentEvent.ServerStatusEvent(serverId.toString(), ServerStatus.HEALTHY))
            }
            lc.start(server)
            val updated = repos.serverRepository.findById(serverId)!!
            DesiredStatus.fromDb(updated.desiredStatus) shouldBe DesiredStatus.RUNNING
            delivered() shouldBe true
            gateway.sent.single().second.hasServerDesiredState() shouldBe true
        }

        test("start - timeout - throws ContainerLifecycleException") {
            val server = serverRow()
            val lc = lifecycle(startTimeout = 100.milliseconds)
            shouldThrow<ContainerLifecycleException> {
                lc.start(server)
            }
        }

        test("stop - waits for STOPPED, sets desired_status and records spec delivery") {
            val server = serverRow()
            val lc = lifecycle()
            launch {
                delay(50.milliseconds)
                events.emit(AgentEvent.ServerStatusEvent(serverId.toString(), ServerStatus.STOPPED))
            }
            lc.stop(server, nodeId.toString())
            val updated = repos.serverRepository.findById(serverId)!!
            DesiredStatus.fromDb(updated.desiredStatus) shouldBe DesiredStatus.STOPPED
            delivered() shouldBe true
        }

        test("stop - agent not connected - throws BadGatewayException and records non-delivery") {
            val server = serverRow()
            val lc = lifecycle(gw = TestAgentGateway(agentEvents = events, sendResult = false))
            shouldThrow<BadGatewayException> {
                lc.stop(server, nodeId.toString())
            }
            delivered() shouldBe false
        }

        test("remove - waits for STOPPED before sending remove command") {
            val server = serverRow()
            val lc = lifecycle()
            launch {
                delay(50.milliseconds)
                events.emit(AgentEvent.ServerStatusEvent(serverId.toString(), ServerStatus.STOPPED))
            }
            lc.remove(server, nodeId.toString())
            gateway.sent.size shouldBe 1
            gateway.sent[0].second.hasRemoveContainer() shouldBe true
        }
    })
