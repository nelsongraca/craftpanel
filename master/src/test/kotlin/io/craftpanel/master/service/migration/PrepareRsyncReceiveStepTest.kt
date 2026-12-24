package io.craftpanel.master.service.migration
import io.craftpanel.master.*
import io.craftpanel.master.database.schema.Nodes
import io.craftpanel.master.domain.AgentEvent
import io.craftpanel.master.domain.ServerType
import io.craftpanel.master.service.*
import io.craftpanel.master.service.migration.steps.PrepareRsyncReceiveStep
import io.craftpanel.master.service.repo.*
import io.craftpanel.master.service.repo.impl.*
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

class PrepareRsyncReceiveStepTest :
    FunSpec({
        lateinit var events: MutableSharedFlow<AgentEvent>
        lateinit var gateway: TestAgentGateway
        lateinit var targetNodeId: Uuid

        beforeTest {
            TestDatabase.initIfNeeded()
            TestDatabase.reset()
            events = MutableSharedFlow(extraBufferCapacity = 16)
            gateway = TestAgentGateway(agentEvents = events)
            targetNodeId = transaction {
                Nodes.insert {
                    it[Nodes.hostname] = "target"
                    it[Nodes.displayName] = "target"
                    it[Nodes.publicIp] = "1.2.3.4"
                    it[Nodes.privateIp] = "10.0.0.1"
                    it[Nodes.tokenHash] = "a".repeat(64)
                    it[Nodes.status] = "ACTIVE"
                    it[Nodes.totalRamMb] = 8192
                    it[Nodes.totalCpuMillicores] = 0
                    it[Nodes.portRangeStart] = 25565
                    it[Nodes.portRangeEnd] = 25600
                }[Nodes.id].let { id -> Uuid.parse(id.toString()) }
            }
        }

        fun plan() = MigrationPlan(
            migrationId = Uuid.random(),
            migrationIdStr = "mig-1",
            serverId = Uuid.random(),
            serverIdStr = "srv-1",
            sourceNodeId = Uuid.random(),
            sourceNodeIdStr = "src-1",
            targetNodeId = targetNodeId,
            targetNodeIdStr = "tgt-1",
            rsyncImage = "alpine",
            playerWarningMessage = "Server restarting",
            containerNamePrefix = "craftpanel",
            serverRow = ServerView(
                id = Uuid.random(), name = "test", displayName = "test",
                description = null, nodeId = Uuid.random(), networkId = null,
                serverType = ServerType.VANILLA, mcVersion = "1.21.4", status = "RUNNING",
                hostPort = 25565, memoryMb = 1024, cpuLimitMillicores = 0,
                exposedExternally = false, publicSubdomain = null,
                dnsRecordId = null, dnsRecordName = null, customHostname = null,
                configMode = "MANAGED", stopCommand = "stop", itzgImageTag = "latest",
                backupSchedule = null, backupMaxCount = 0,
                backupScheduleLastFired = null, lastPlayerCount = null,
                lastPlayerNames = null, lastPlayerUpdate = null, lastSeenAt = null,
                createdAt = "", updatedAt = ""
            ),
            targetNodeRow = NodeRow(
                id = targetNodeId, displayName = "target", hostname = "target",
                publicIp = "1.2.3.4", privateIp = "10.0.0.1", tokenHash = "",
                status = "ACTIVE", health = "HEALTHY", totalRamMb = 8192, totalCpuMillicores = 0,
                systemRamUsedMb = null, portRangeStart = 25565, portRangeEnd = 25600,
                swarmActive = false, agentVersion = null, lastSeenAt = null,
                createdAt = "", updatedAt = ""
            ),
            targetPrivateIp = "10.0.0.1"
        )

        fun coord(scope: TestScope, gw: TestAgentGateway = gateway): MigrationCoordinator {
            val repos = TestRepositories()
            return MigrationCoordinator(
                migrationRepository = repos.migrationRepository,
                serverRepository = repos.serverRepository,
                portAllocator = createTestPortAllocator(repos.portRepository),
                proxyBackendRepository = repos.proxyBackendRepository,
                nodeRepository = NodeRepositoryImpl(),
                gateway = gw,
                dnsProvider = null,
                lifecycle = ContainerLifecycle(
                    gateway = TestAgentGateway(),
                    modService = ModService(modRepository = repos.modRepository, serverRepository = repos.serverRepository),
                    serverIntent = ServerIntent(repos.serverRepository),
                    envVarsRepository = repos.envVarsRepository,
                    extraPortRepository = repos.extraPortRepository,
                    serverHostnames = ServerHostnames(SettingsProvider(SettingsRepositoryImpl()), repos.serverRepository)
                ),
                serverHostnames = ServerHostnames(SettingsProvider(SettingsRepositoryImpl()), repos.serverRepository),
                scope = scope,
                eventFlow = null
            )
        }

        test("Success when gateway returns RsyncReadyEvent within timeout") {
            runTest {
                val p = plan()
                val c = coord(this)
                val port = c.rsyncSession(p).allocatePort()
                launch {
                    delay(50.milliseconds)
                    events.emit(AgentEvent.RsyncReadyEvent("mig-1", "secret123"))
                }
                val result = PrepareRsyncReceiveStep().execute(p, c)
                result.shouldBeInstanceOf<StepResult.Success>()
                c.rsyncSession(p).allocatedPort shouldBe port
                gateway.sent.last().second.prepareRsyncReceive.port shouldBe port
            }
        }

        test("Failure when sendToNode returns false") {
            runTest {
                val p = plan()
                val badGateway = TestAgentGateway(agentEvents = events, sendResult = false)
                val c = coord(this, badGateway)
                c.rsyncSession(p).allocatePort()
                val result = PrepareRsyncReceiveStep().execute(p, c)
                result.shouldBeInstanceOf<StepResult.Failure>()
            }
        }

        test("Failure when no event within timeout") {
            runTest {
                val p = plan()
                val c = coord(this)
                c.rsyncSession(p).allocatePort()
                val result = PrepareRsyncReceiveStep().execute(p, c)
                result.shouldBeInstanceOf<StepResult.Failure>()
            }
        }
    })
