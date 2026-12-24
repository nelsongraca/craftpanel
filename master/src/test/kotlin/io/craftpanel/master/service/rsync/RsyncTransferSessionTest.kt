package io.craftpanel.master.service.rsync

import io.craftpanel.master.TestAgentGateway
import io.craftpanel.master.TestDatabase
import io.craftpanel.master.TestRepositories
import io.craftpanel.master.database.schema.Nodes
import io.craftpanel.master.domain.AgentEvent
import io.craftpanel.master.service.PortAllocator
import io.craftpanel.master.service.repo.impl.NodeRepositoryImpl
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

class RsyncTransferSessionTest :
    FunSpec({

        lateinit var repos: TestRepositories
        lateinit var events: MutableSharedFlow<AgentEvent>
        lateinit var gateway: TestAgentGateway
        lateinit var targetNodeId: Uuid

        beforeTest {
            TestDatabase.initIfNeeded()
            TestDatabase.reset()
            repos = TestRepositories()
            events = MutableSharedFlow(extraBufferCapacity = 32)
            gateway = TestAgentGateway(agentEvents = events)
            targetNodeId = transaction {
                Nodes.insert {
                    it[Nodes.hostname] = "target"
                    it[Nodes.displayName] = "target"
                    it[Nodes.publicIp] = "1.2.3.4"
                    it[Nodes.privateIp] = "10.0.0.2"
                    it[Nodes.tokenHash] = "a".repeat(64)
                    it[Nodes.status] = "ACTIVE"
                    it[Nodes.totalRamMb] = 8192
                    it[Nodes.totalCpuMillicores] = 0
                    it[Nodes.portRangeStart] = 25565
                    it[Nodes.portRangeEnd] = 25600
                }[Nodes.id].let { id -> Uuid.parse(id.toString()) }
            }
        }

        fun newSession(scope: TestScope, sourceNodeId: Uuid = Uuid.random(), sourceServerId: String? = null, gw: TestAgentGateway = gateway) = RsyncTransferSession(
            spec = RsyncTransferSpec(
                transferId = "job-1",
                serverId = "srv-target",
                sourceServerId = sourceServerId,
                sourceNodeId = sourceNodeId,
                targetNodeId = targetNodeId,
                targetPrivateIp = "10.0.0.2",
                rsyncImage = "alpine",
                containerNamePrefix = "craftpanel"
            ),
            gateway = gw,
            portAllocator = PortAllocator(NodeRepositoryImpl(), repos.portRepository),
            scope = scope
        )

        suspend fun TestScope.prepare(session: RsyncTransferSession, password: String = "pw") {
            session.allocatePort()
            launch {
                delay(10.milliseconds)
                events.emit(AgentEvent.RsyncReadyEvent("job-1", password))
            }
            session.prepareReceiver(1.seconds)
        }

        test("allocates, prepares, runs a pass with password and progress, then cleans up") {
            runTest {
                val session = newSession(this)
                session.allocatePort() shouldBe 25565
                launch {
                    delay(10.milliseconds)
                    events.emit(AgentEvent.RsyncReadyEvent("job-1", "secret-pw"))
                }
                session.prepareReceiver(1.seconds)

                val progress = mutableListOf<RsyncPassProgress>()
                launch {
                    delay(10.milliseconds)
                    events.emit(AgentEvent.RsyncProgressEvent("job-1", true, 50, 1024, "copying"))
                    events.emit(AgentEvent.RsyncCompleteEvent("job-1", true, true, ""))
                }
                session.runPass(
                    isFinalPass = true,
                    timeout = 1.seconds,
                    onProgress = { progress += it }
                )

                progress shouldContainExactly listOf(RsyncPassProgress(true, 50, 1024, "copying"))
                val prepare = gateway.sent[0]
                prepare.first shouldBe targetNodeId.toString()
                prepare.second.hasPrepareRsyncReceive() shouldBe true
                prepare.second.prepareRsyncReceive.port shouldBe 25565
                val start = gateway.sent[1]
                start.second.hasStartRsync() shouldBe true
                start.second.startRsync.destinationPort shouldBe 25565
                start.second.startRsync.rsyncPassword shouldBe "secret-pw"
                start.second.startRsync.isFinalPass shouldBe true
                start.second.startRsync.rsyncImage shouldBe "alpine"

                session.close()
                session.close()
                val removes = gateway.sent.filter { it.second.hasRemoveContainer() }
                removes.size shouldBe 1
                removes.single().second.removeContainer.containerName shouldBe "craftpanel-rsync-recv-job-1"
                repos.portRepository.findUsedPortsOnNode(targetNodeId).shouldBeEmpty()
            }
        }

        test("same-node transfers use loopback; cross-node uses the target private IP") {
            runTest {
                val sameNode = newSession(this, sourceNodeId = targetNodeId)
                sameNode.destinationIp shouldBe "127.0.0.1"

                val crossNode = newSession(this, sourceNodeId = Uuid.random())
                crossNode.destinationIp shouldBe "10.0.0.2"
            }
        }

        test("clone pass carries sourceServerId and include/exclude patterns") {
            runTest {
                val session = newSession(this, sourceServerId = "srv-source")
                prepare(session)
                launch {
                    delay(10.milliseconds)
                    events.emit(AgentEvent.RsyncCompleteEvent("job-1", false, true, ""))
                }
                session.runPass(
                    isFinalPass = false,
                    timeout = 1.seconds,
                    include = listOf("*/", "world/"),
                    exclude = listOf("*.log", "*")
                )
                val start = gateway.sent.last().second.startRsync
                start.serverId shouldBe "srv-target"
                start.sourceServerId shouldBe "srv-source"
                start.isFinalPass shouldBe false
                start.includePatternsList shouldContainExactly listOf("*/", "world/")
                start.excludePatternsList shouldContainExactly listOf("*.log", "*")
                start.destinationIp shouldBe "10.0.0.2"
                session.close()
            }
        }

        test("pass ignores events for another id or pass") {
            runTest {
                val session = newSession(this)
                prepare(session)
                launch {
                    delay(10.milliseconds)
                    events.emit(AgentEvent.RsyncProgressEvent("other", false, 10, 1, "x"))
                    events.emit(AgentEvent.RsyncProgressEvent("job-1", true, 20, 2, "x"))
                    events.emit(AgentEvent.RsyncCompleteEvent("other", false, true, ""))
                    events.emit(AgentEvent.RsyncCompleteEvent("job-1", true, true, ""))
                    events.emit(AgentEvent.RsyncCompleteEvent("job-1", false, true, ""))
                }
                val progress = mutableListOf<RsyncPassProgress>()
                session.runPass(false, 1.seconds, onProgress = { progress += it })
                progress.shouldBeEmpty()
                session.close()
            }
        }

        test("prepare fails when the target node is disconnected") {
            runTest {
                val unavailable = TestAgentGateway(agentEvents = events, sendResult = false)
                val session = newSession(this, gw = unavailable)
                session.allocatePort()
                val failure = shouldThrow<RsyncTransferException> { session.prepareReceiver(1.seconds) }
                failure.message shouldBe "Target node is not connected"
                session.close()
                repos.portRepository.findUsedPortsOnNode(targetNodeId).shouldBeEmpty()
            }
        }

        test("prepare fails on timeout") {
            runTest {
                val session = newSession(this)
                session.allocatePort()
                val failure = shouldThrow<RsyncTransferException> { session.prepareReceiver(50.milliseconds) }
                failure.message shouldContain "Timed out"
                session.close()
            }
        }

        test("pass fails when the source node is disconnected") {
            runTest {
                val failStart = TestAgentGateway(agentEvents = events, failStartRsync = true)
                val session = newSession(this, gw = failStart)
                prepare(session)
                val failure = shouldThrow<RsyncTransferException> {
                    session.runPass(false, 1.seconds)
                }
                failure.message shouldBe "Source node is not connected"
                session.close()
            }
        }

        test("pass fails when the agent reports a remote rsync failure") {
            runTest {
                val session = newSession(this)
                prepare(session)
                launch {
                    delay(10.milliseconds)
                    events.emit(AgentEvent.RsyncCompleteEvent("job-1", false, false, "rsync error"))
                }
                val failure = shouldThrow<RsyncTransferException> {
                    session.runPass(false, 1.seconds)
                }
                failure.message shouldBe "rsync error"
                session.close()
            }
        }

        test("pass fails on timeout") {
            runTest {
                val session = newSession(this)
                prepare(session)
                val failure = shouldThrow<RsyncTransferException> {
                    session.runPass(false, 50.milliseconds)
                }
                failure.message shouldContain "Timed out"
                session.close()
            }
        }
    })
