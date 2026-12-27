package io.craftpanel.master.service

import io.craftpanel.master.TestAgentGateway
import io.craftpanel.master.TestDatabase
import io.craftpanel.master.TestRepositories
import io.craftpanel.master.database.entity.EnvVar
import io.craftpanel.master.database.schema.Nodes
import io.craftpanel.master.database.schema.ServerEnvVars
import io.craftpanel.master.database.schema.Servers
import io.craftpanel.master.domain.DesiredStatus
import io.craftpanel.master.domain.ServerType
import io.craftpanel.master.service.repo.ServerView
import io.craftpanel.master.testServerSpecSync
import io.craftpanel.master.util.toUtcString
import io.craftpanel.proto.ServerDesiredState
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

class ServerSpecSyncTest :
    FunSpec({

        val repos = TestRepositories()
        lateinit var nodeId: Uuid
        lateinit var serverId: Uuid

        beforeTest {
            TestDatabase.initIfNeeded()
            TestDatabase.reset()
            nodeId = transaction {
                Nodes.insert {
                    it[Nodes.hostname] = "n-${Uuid.random()}"
                    it[Nodes.displayName] = "n"
                    it[Nodes.publicIp] = "1.2.3.4"
                    it[Nodes.privateIp] = "10.0.0.1"
                    it[Nodes.tokenHash] = "a".repeat(64)
                    it[Nodes.status] = "ACTIVE"
                    it[Nodes.totalRamMb] = 8192
                    it[Nodes.totalCpuMillicores] = 0
                    it[Nodes.portRangeStart] = 25565
                    it[Nodes.portRangeEnd] = 25600
                }[Nodes.id].value
            }
            serverId = transaction {
                Servers.insert {
                    it[Servers.nodeId] = nodeId
                    it[Servers.name] = "s-${Uuid.random()}"
                    it[Servers.hostPort] = 25565
                    it[Servers.memoryMb] = 1024
                    it[Servers.status] = "HEALTHY"
                    it[Servers.desiredStatus] = "RUNNING"
                }[Servers.id].value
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
                        bedrockEnabled = r[Servers.bedrockEnabled],
                        bedrockSignallingPort = r[Servers.bedrockSignallingPort],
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

        fun addEnvVar(key: String, value: String) = transaction {
            EnvVar.new {
                this.serverId = EntityID(serverId, Servers)
                this.key = key
                this.value = value
            }
        }

        fun pending(): Boolean = transaction {
            Servers.selectAll().where { Servers.id eq serverId }.first()[Servers.restartPending]
        }

        fun delivered(): Boolean = transaction {
            Servers.selectAll().where { Servers.id eq serverId }.first()[Servers.specDelivered]
        }

        test("buildStartSpec carries the NetherNet signalling port only when Bedrock is enabled") {
            transaction {
                Servers.update({ Servers.id eq serverId }) {
                    it[bedrockEnabled] = true
                    it[bedrockSignallingPort] = 19132
                }
            }
            testServerSpecSync(repos).buildStartSpec(serverRow()).bedrockSignallingPort shouldBe 19132

            transaction {
                Servers.update({ Servers.id eq serverId }) {
                    it[bedrockEnabled] = false
                }
            }
            testServerSpecSync(repos).buildStartSpec(serverRow()).bedrockSignallingPort shouldBe 0
        }

        // ── sendDesiredState ───────────────────────────────────────────────────

        test("sendDesiredState - sends envelope and records delivery") {
            transaction {
                Servers.update({ Servers.id eq serverId }) { it[Servers.specDelivered] = false }
            }
            val gw = TestAgentGateway()
            val sync = testServerSpecSync(repos, gw)
            val server = serverRow()

            val ok = sync.sendDesiredState(server, DesiredStatus.RUNNING)

            ok shouldBe true
            gw.sent.size shouldBe 1
            val msg = gw.sent[0].second
            msg.hasServerDesiredState() shouldBe true
            msg.serverDesiredState.desired shouldBe ServerDesiredState.Desired.RUNNING
            msg.serverDesiredState.serverId shouldBe serverId.toString()
            delivered() shouldBe true
        }

        test("sendDesiredState - agent not connected returns false and records non-delivery") {
            val gw = TestAgentGateway(sendResult = false)
            val sync = testServerSpecSync(repos, gw)

            val ok = sync.sendDesiredState(serverRow(), DesiredStatus.RUNNING)

            ok shouldBe false
            delivered() shouldBe false
        }

        test("sendDesiredState - carries the JVM metrics policy with the default interval") {
            val gw = TestAgentGateway()
            val sync = testServerSpecSync(repos, gw)
            val ok = sync.sendDesiredState(serverRow(), DesiredStatus.RUNNING)
            ok shouldBe true
            val policy = gw.sent.single().second.serverDesiredState.jvmMetrics
            policy.enabled shouldBe true
            policy.pollIntervalSeconds shouldBe 30
        }

        test("sendDesiredState - carries a disabled toggle and the configured interval") {
            transaction {
                Servers.update({ Servers.id eq serverId }) { it[Servers.jvmMetricsEnabled] = false }
            }
            val gw = TestAgentGateway()
            val sync = testServerSpecSync(repos, gw, jvmMetricsPollIntervalProvider = { 45 })
            sync.sendDesiredState(serverRow(), DesiredStatus.RUNNING)
            val policy = gw.sent.single().second.serverDesiredState.jvmMetrics
            policy.enabled shouldBe false
            policy.pollIntervalSeconds shouldBe 45
        }

        // ── buildStartSpec ─────────────────────────────────────────────────────

        test("buildStartSpec - vanilla server - correct fields") {
            val server = serverRow()
            val cmd = testServerSpecSync(repos).buildStartSpec(server)
            cmd.serverId shouldBe serverId.toString()
            cmd.containerName shouldBe "craftpanel-$serverId"
            cmd.image shouldBe "itzg/minecraft-server:latest"
            cmd.envVarsMap["EULA"] shouldBe "TRUE"
            cmd.envVarsMap["SERVER_PORT"] shouldBe "25565"
            cmd.internalListenPort shouldBe 25565
            cmd.dataContainerPath shouldBe "/data"
            cmd.dataDirName shouldBe ""
        }

        test("buildStartSpec - carries the data-dir override") {
            transaction {
                Servers.update({ Servers.id eq serverId }) { it[Servers.dataDirName] = "survival" }
            }
            val cmd = testServerSpecSync(repos).buildStartSpec(serverRow())
            cmd.dataDirName shouldBe "survival"
        }

        test("buildStartSpec - unexposed server carries no mc-router routing label") {
            val cmd = testServerSpecSync(repos).buildStartSpec(serverRow())
            cmd.publicHostname shouldBe ""
            cmd.publicHostname shouldNotContain ".mc.internal"
        }

        test("buildStartSpec - custom hostname becomes the routing label") {
            transaction {
                Servers.update({ Servers.id eq serverId }) {
                    it[Servers.customHostname] = "play.example.com"
                }
            }
            testServerSpecSync(repos).buildStartSpec(serverRow()).publicHostname shouldBe "play.example.com"
        }

        test("buildStartSpec - managed and custom hostnames are both routed") {
            transaction {
                Servers.update({ Servers.id eq serverId }) {
                    it[Servers.exposedExternally] = true
                    it[Servers.publicSubdomain] = "survival"
                    it[Servers.dnsRecordName] = "survival.example.com"
                    it[Servers.customHostname] = "play.example.com, alt.example.com"
                }
            }
            testServerSpecSync(repos).buildStartSpec(serverRow()).publicHostname shouldBe
                "survival.example.com,play.example.com,alt.example.com"
        }

        test("buildStartSpec - proxy server type - data container path is /server") {
            val proxyId = transaction {
                Servers.insert {
                    it[Servers.nodeId] = nodeId
                    it[Servers.name] = "test-proxy"
                    it[Servers.displayName] = "test-proxy"
                    it[Servers.serverType] = "VELOCITY"
                    it[Servers.mcVersion] = "latest"
                    it[Servers.itzgImageTag] = "latest"
                    it[Servers.hostPort] = 25566
                    it[Servers.memoryMb] = 1024
                    it[Servers.cpuLimitMillicores] = 0
                    it[Servers.status] = "STOPPED"
                }[Servers.id].let { Uuid.parse(it.toString()) }
            }
            val server = serverRow(proxyId)
            val cmd = testServerSpecSync(repos).buildStartSpec(server)
            cmd.image shouldBe "itzg/mc-proxy:latest"
            cmd.dataContainerPath shouldBe "/server"
            cmd.internalListenPort shouldBe 25577
            cmd.envVarsMap["SERVER_PORT"] shouldBe "25577"
            cmd.containerUser shouldBe ""
        }

        test("buildStartSpec - PICOLIMBO server type - sets containerUser to 1000:1000") {
            val picolimboId = transaction {
                Servers.insert {
                    it[Servers.nodeId] = nodeId
                    it[Servers.name] = "test-picolimbo"
                    it[Servers.displayName] = "test-picolimbo"
                    it[Servers.serverType] = "PICOLIMBO"
                    it[Servers.mcVersion] = "1.21.4"
                    it[Servers.itzgImageTag] = "latest"
                    it[Servers.hostPort] = 25567
                    it[Servers.memoryMb] = 512
                    it[Servers.cpuLimitMillicores] = 0
                    it[Servers.status] = "STOPPED"
                }[Servers.id].let { Uuid.parse(it.toString()) }
            }
            val server = serverRow(picolimboId)
            val cmd = testServerSpecSync(repos).buildStartSpec(server)
            cmd.image shouldBe "ghcr.io/quozul/picolimbo:latest"
            cmd.dataContainerPath shouldBe "/usr/src/app"
            cmd.containerUser shouldBe "1000:1000"
        }

        test("buildStartSpec - is not affected by the JVM metrics toggle (policy rides the envelope)") {
            val before = testServerSpecSync(repos).buildStartSpec(serverRow())
            transaction {
                Servers.update({ Servers.id eq serverId }) { it[Servers.jvmMetricsEnabled] = false }
            }
            testServerSpecSync(repos).buildStartSpec(serverRow()) shouldBe before
        }

        test("buildStartSpec - CUSTOM server type - injects CUSTOM_SERVER and forces VERSION=LATEST") {
            val customId = transaction {
                Servers.insert {
                    it[Servers.nodeId] = nodeId
                    it[Servers.name] = "test-custom"
                    it[Servers.displayName] = "test-custom"
                    it[Servers.serverType] = "CUSTOM"
                    it[Servers.mcVersion] = "1.21.4"
                    it[Servers.itzgImageTag] = "latest"
                    it[Servers.hostPort] = 25570
                    it[Servers.memoryMb] = 1024
                    it[Servers.cpuLimitMillicores] = 0
                    it[Servers.status] = "STOPPED"
                    it[Servers.customServerJar] = "/data/my-server.jar"
                    it[Servers.configMode] = "MANUAL"
                }[Servers.id].let { Uuid.parse(it.toString()) }
            }
            val row = serverRow(customId).copy(
                containerProtocol = "UDP",
                containerListenPort = 25566,
                disableHealthcheck = true,
                forceRedownload = true
            )
            val cmd = testServerSpecSync(repos).buildStartSpec(row)
            cmd.image shouldBe "itzg/minecraft-server:latest"
            cmd.dataContainerPath shouldBe "/data"
            cmd.internalListenPort shouldBe 25566
            cmd.containerProtocol shouldBe "UDP"
            cmd.envVarsMap["TYPE"] shouldBe "CUSTOM"
            cmd.envVarsMap["VERSION"] shouldBe "LATEST"
            cmd.envVarsMap["SERVER_PORT"] shouldBe "25566"
            cmd.envVarsMap["CUSTOM_SERVER"] shouldBe "/data/my-server.jar"
            cmd.envVarsMap["DISABLE_HEALTHCHECK"] shouldBe "true"
            cmd.envVarsMap["FORCE_REDOWNLOAD"] shouldBe "true"
            cmd.envVarsMap["OVERRIDE_SERVER_PROPERTIES"] shouldBe "false"
        }

        test("buildStartSpec - MANUAL config mode - injects OVERRIDE_SERVER_PROPERTIES=false and keeps JVM vars") {
            transaction {
                Servers.update({ Servers.id eq serverId }) {
                    it[Servers.configMode] = "MANUAL"
                }
                ServerEnvVars.insert {
                    it[ServerEnvVars.serverId] = serverId
                    it[ServerEnvVars.key] = "USE_AIKAR_FLAGS"
                    it[ServerEnvVars.value] = "true"
                }
                ServerEnvVars.insert {
                    it[ServerEnvVars.serverId] = EntityID(serverId, Servers)
                    it[ServerEnvVars.key] = "USE_MEOWICE_FLAGS"
                    it[ServerEnvVars.value] = "true"
                }
                ServerEnvVars.insert {
                    it[ServerEnvVars.serverId] = EntityID(serverId, Servers)
                    it[ServerEnvVars.key] = "JVM_OPTS"
                    it[ServerEnvVars.value] = "-Xmx4G"
                }
                ServerEnvVars.insert {
                    it[ServerEnvVars.serverId] = EntityID(serverId, Servers)
                    it[ServerEnvVars.key] = "JVM_XX_OPTS"
                    it[ServerEnvVars.value] = "-XX:+UseG1GC"
                }
                ServerEnvVars.insert {
                    it[ServerEnvVars.serverId] = EntityID(serverId, Servers)
                    it[ServerEnvVars.key] = "DIFFICULTY"
                    it[ServerEnvVars.value] = "hard"
                }
            }
            val server = serverRow()
            val cmd = testServerSpecSync(repos).buildStartSpec(server)
            cmd.envVarsMap["OVERRIDE_SERVER_PROPERTIES"] shouldBe "false"
            cmd.envVarsMap["USE_AIKAR_FLAGS"] shouldBe "true"
            cmd.envVarsMap["USE_MEOWICE_FLAGS"] shouldBe "true"
            cmd.envVarsMap["JVM_OPTS"] shouldBe "-Xmx4G"
            cmd.envVarsMap["JVM_XX_OPTS"] shouldBe "-XX:+UseG1GC"
            cmd.envVarsMap["DIFFICULTY"] shouldBe "hard"
            cmd.envVarsMap["MEMORY"] shouldNotBe null
        }

        test("buildStartSpec - MANAGED config mode - no OVERRIDE_SERVER_PROPERTIES") {
            transaction {
                ServerEnvVars.insert {
                    it[ServerEnvVars.serverId] = EntityID(serverId, Servers)
                    it[ServerEnvVars.key] = "USE_AIKAR_FLAGS"
                    it[ServerEnvVars.value] = "true"
                }
            }
            val server = serverRow()
            val cmd = testServerSpecSync(repos).buildStartSpec(server)
            cmd.envVarsMap.containsKey("OVERRIDE_SERVER_PROPERTIES") shouldBe false
            cmd.envVarsMap["USE_AIKAR_FLAGS"] shouldBe "true"
        }

        // ── reconcile ──────────────────────────────────────────────────────────

        // Reproduction of the reported bug: adding an env var must push the refreshed spec to the
        // agent, otherwise a later (in-server) restart recreates from the stale spec.
        test("a spec change on a RUNNING server flags pending and pushes the refreshed spec") {
            val gw = TestAgentGateway()
            val sync = testServerSpecSync(repos, gw)

            sync.reconcile(serverId) { addEnvVar("MARKER", "changed") }

            gw.sent.size shouldBe 1
            gw.sent.single().second.serverDesiredState.forceRestart shouldBe false
            gw.sent.single().second.serverDesiredState.spec.envVarsMap["MARKER"] shouldBe "changed"
            pending() shouldBe true
            delivered() shouldBe true
        }

        test("a mutation that does not change the spec flags nothing and pushes nothing") {
            val gw = TestAgentGateway()
            val sync = testServerSpecSync(repos, gw)

            sync.reconcile(serverId) { /* no change */ }

            gw.sent shouldBe emptyList()
            pending() shouldBe false
        }

        test("a spec change while stopped flags pending without pushing (the next start carries it)") {
            transaction {
                Servers.update({ Servers.id eq serverId }) {
                    it[Servers.desiredStatus] = "STOPPED"
                    it[Servers.status] = "STOPPED"
                }
            }
            val gw = TestAgentGateway()
            val sync = testServerSpecSync(repos, gw)

            sync.reconcile(serverId) { addEnvVar("MARKER", "changed") }

            gw.sent shouldBe emptyList()
            pending() shouldBe true
            delivered() shouldBe true
        }

        test("a failed push records spec_delivered=false so the marker is not cleared early") {
            val gw = TestAgentGateway(sendResult = false)
            val sync = testServerSpecSync(repos, gw)

            sync.reconcile(serverId) { addEnvVar("MARKER", "changed") }

            pending() shouldBe true
            delivered() shouldBe false
        }

        test("restartRequired only flags pending and leaves delivery untouched") {
            val gw = TestAgentGateway()
            val sync = testServerSpecSync(repos, gw)
            transaction {
                Servers.update({ Servers.id eq serverId }) { it[Servers.specDelivered] = false }
            }

            sync.restartRequired(serverId)

            pending() shouldBe true
            delivered() shouldBe false
            gw.sent shouldBe emptyList()
        }

        // ── defaultHeapMb (MEMORY heuristic) ──────────────────────────────────

        test("defaultHeapMb reserves a 512MB base plus 12.5% for non-heap") {
            defaultHeapMb(2048) shouldBe 1280
            defaultHeapMb(4096) shouldBe 3072
            defaultHeapMb(8192) shouldBe 6656
        }

        test("defaultHeapMb floors the heap at half the container for tiny servers") {
            defaultHeapMb(512) shouldBe 256
            defaultHeapMb(1024) shouldBe 512
        }

        test("defaultHeapMb is non-positive safe") {
            defaultHeapMb(0) shouldBe 0
            defaultHeapMb(-1) shouldBe 0
        }
    })
