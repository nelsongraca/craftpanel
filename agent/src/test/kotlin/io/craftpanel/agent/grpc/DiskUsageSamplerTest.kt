package io.craftpanel.agent.grpc

import io.craftpanel.agent.config.AgentConfig
import io.craftpanel.agent.config.RuntimeSettings
import io.craftpanel.agent.config.RuntimeSettingsStore
import io.craftpanel.agent.desired.DesiredStateStore
import io.craftpanel.agent.grpc.handlers.ServerDataDirs
import io.craftpanel.agent.runtime.OutboundSink
import io.craftpanel.proto.AgentMessage
import io.craftpanel.proto.ServerDesiredState
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * The sampler is deliberately serialised and slow: one server per tick, hourly while running and
 * six-hourly while stopped. These cases pin the scheduling rules and the emitted payload.
 */
class DiskUsageSamplerTest :
    FunSpec({

        lateinit var base: Path
        lateinit var store: DesiredStateStore
        lateinit var settingsStore: RuntimeSettingsStore
        var channel = Channel<AgentMessage>(Channel.UNLIMITED)
        val sink = OutboundSink()
        var now = 0L

        fun config() = AgentConfig(
            profile = "dev",
            masterAddress = "localhost",
            masterPort = 50051,
            masterHttpPort = 8080,
            tlsCertPath = "",
            caCertFilePath = "/tmp/craftpanel-test-ca.crt",
            bootstrapToken = "test-token-16chars",
            keyFilePath = "/tmp/craftpanel-test-node.key",
            dockerSocketPath = "unix:///var/run/docker.sock",
            dataBasePath = base.resolve("data").toString(),
            // Deliberately different from dataBasePath: the sampler must walk the container-visible
            // path. Using the host path here (as ContainerOperator does for bind mounts) would find
            // nothing inside the agent container — this mismatch is what pins that.
            hostDataBasePath = base.resolve("host-data").toString(),
            serversByNameRoot = base.resolve("sbn").toString(),
            backupsByServerRoot = base.resolve("bbs").toString(),
            mcRouterImage = "itzg/mc-router:latest",
            mcRouterUpdateOnStart = false,
            mcRouterContainerName = "",
            publicIpUrl = "",
            hostnameOverride = "",
            systemReservedRamMb = 0,
            systemReservedCpuMillicores = 0,
            craftpanelNetwork = "craftpanel",
            containerNamePrefix = "craftpanel",
            privateIpOverride = ""
        )

        fun sampler() = DiskUsageSampler(store, config(), settingsStore, sink, clock = { now })

        fun intervals(runningSeconds: Int, stoppedSeconds: Int) {
            settingsStore.apply(
                RuntimeSettings(
                    diskUsageRunningIntervalSeconds = runningSeconds,
                    diskUsageStoppedIntervalSeconds = stoppedSeconds
                )
            )
        }

        fun drain(): List<AgentMessage> = generateSequence { channel.tryReceive().getOrNull() }.toList()

        fun assign(serverId: String, desired: ServerDesiredState.Desired) {
            store.upsert(serverId) { it.copy(desired = desired) }
        }

        fun writeData(serverId: String, bytes: Int, dataDirName: String? = null) {
            val dir = base.resolve("data").resolve("servers").resolve(dataDirName ?: serverId)
            Files.createDirectories(dir)
            Files.write(dir.resolve("world.dat"), ByteArray(bytes))
        }

        beforeEach {
            base = Files.createTempDirectory("disk-usage")
            store = DesiredStateStore()
            settingsStore = RuntimeSettingsStore(base.resolve("runtime-settings.json").toFile())
            channel = Channel(Channel.UNLIMITED)
            sink.attach(AgentOutbound(channel, "node-1"))
            now = 0L
            ServerDataDirs.clear()
        }

        afterEach {
            sink.detach()
            ServerDataDirs.clear()
            base.toFile().deleteRecursively()
        }

        test("emits the measured size for a due server") {
            runTest {
                assign("srv-1", ServerDesiredState.Desired.RUNNING)
                writeData("srv-1", 128)

                sampler().tick() shouldBe "srv-1"

                val message = drain().single()
                message.diskUsage.serverId shouldBe "srv-1"
                message.diskUsage.usedBytes shouldBe 128
                message.diskUsage.hasRecordedAt() shouldBe true
            }
        }

        test("honours an admin data directory override") {
            runTest {
                ServerDataDirs.put("srv-1", "survival")
                assign("srv-1", ServerDesiredState.Desired.RUNNING)
                writeData("srv-1", 77, dataDirName = "survival")

                sampler().tick() shouldBe "srv-1"
                drain().single().diskUsage.usedBytes shouldBe 77
            }
        }

        test("measures at most one server per tick, spreading across the node") {
            runTest {
                assign("srv-1", ServerDesiredState.Desired.RUNNING)
                assign("srv-2", ServerDesiredState.Desired.RUNNING)
                writeData("srv-1", 10)
                writeData("srv-2", 20)

                val sampler = sampler()
                val sampled = mutableListOf<String?>()
                repeat(3) { sampled.add(sampler.tick()) }

                // The order between equally stale servers is unspecified; both must be covered first.
                sampled.take(2).shouldContainExactlyInAnyOrder(listOf("srv-1", "srv-2"))
                sampled[2] shouldBe null
            }
        }

        test("re-samples a running server only after its interval") {
            runTest {
                assign("srv-1", ServerDesiredState.Desired.RUNNING)
                writeData("srv-1", 10)

                val sampler = sampler()
                sampler.tick() shouldBe "srv-1"

                now += 59.minutes.inWholeMilliseconds
                sampler.tick() shouldBe null

                now += 1.minutes.inWholeMilliseconds
                sampler.tick() shouldBe "srv-1"
            }
        }

        test("re-samples a stopped server far less often") {
            runTest {
                assign("srv-1", ServerDesiredState.Desired.STOPPED)
                writeData("srv-1", 10)

                val sampler = sampler()
                sampler.tick() shouldBe "srv-1"

                now += 1.hours.inWholeMilliseconds
                sampler.tick() shouldBe null

                now += 5.hours.inWholeMilliseconds
                sampler.tick() shouldBe "srv-1"
            }
        }

        test("skips a server whose data directory does not exist yet") {
            runTest {
                assign("srv-1", ServerDesiredState.Desired.RUNNING)

                sampler().tick() shouldBe null
                drain() shouldBe emptyList()
            }
        }

        test("picks the stalest server, not just any due one") {
            runTest {
                assign("srv-1", ServerDesiredState.Desired.RUNNING)
                assign("srv-2", ServerDesiredState.Desired.RUNNING)
                writeData("srv-1", 10)
                writeData("srv-2", 20)

                val sampler = sampler()
                val first = sampler.tick()
                now += 1.minutes.inWholeMilliseconds
                val second = sampler.tick()
                second shouldBe (if (first == "srv-1") "srv-2" else "srv-1")

                // Both are now fresh; an hour after its own sample the first one is the stalest again.
                now += 59.minutes.inWholeMilliseconds
                sampler.tick() shouldBe first
            }
        }

        test("ignores servers with no desired state") {
            runTest {
                store.upsert("srv-1") { it.copy(desired = ServerDesiredState.Desired.DESIRED_UNSPECIFIED) }
                writeData("srv-1", 10)

                sampler().tick() shouldBe null
                drain() shouldBe emptyList()
            }
        }

        test("honours a configured running interval instead of the default hour") {
            runTest {
                intervals(runningSeconds = 300, stoppedSeconds = 21_600)
                assign("srv-1", ServerDesiredState.Desired.RUNNING)
                writeData("srv-1", 10)

                val sampler = sampler()
                sampler.tick() shouldBe "srv-1"

                now += 4.minutes.inWholeMilliseconds
                sampler.tick() shouldBe null

                now += 1.minutes.inWholeMilliseconds
                sampler.tick() shouldBe "srv-1"
            }
        }

        test("honours a configured stopped interval") {
            runTest {
                intervals(runningSeconds = 3600, stoppedSeconds = 60)
                assign("srv-1", ServerDesiredState.Desired.STOPPED)
                writeData("srv-1", 10)

                val sampler = sampler()
                sampler.tick() shouldBe "srv-1"

                now += 59_000
                sampler.tick() shouldBe null

                now += 1_000
                sampler.tick() shouldBe "srv-1"
            }
        }

        test("a zero interval disables sampling for that state only") {
            runTest {
                intervals(runningSeconds = 0, stoppedSeconds = 60)
                assign("srv-running", ServerDesiredState.Desired.RUNNING)
                assign("srv-stopped", ServerDesiredState.Desired.STOPPED)
                writeData("srv-running", 10)
                writeData("srv-stopped", 20)

                val sampler = sampler()
                sampler.tick() shouldBe "srv-stopped"

                now += 10.hours.inWholeMilliseconds
                sampler.tick() shouldBe "srv-stopped"
                drain().map { it.diskUsage.serverId } shouldBe listOf("srv-stopped", "srv-stopped")
            }
        }

        test("picks up an interval change without recreating the sampler") {
            runTest {
                intervals(runningSeconds = 3600, stoppedSeconds = 21_600)
                assign("srv-1", ServerDesiredState.Desired.RUNNING)
                writeData("srv-1", 10)

                val sampler = sampler()
                sampler.tick() shouldBe "srv-1"

                now += 2.minutes.inWholeMilliseconds
                sampler.tick() shouldBe null

                intervals(runningSeconds = 60, stoppedSeconds = 21_600)
                sampler.tick() shouldBe "srv-1"
            }
        }
    })
