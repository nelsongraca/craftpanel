package io.craftpanel.master.service

import io.craftpanel.master.TestAgentGateway
import io.craftpanel.master.TestDatabase
import io.craftpanel.master.TestRepositories
import io.craftpanel.master.database.schema.Nodes
import io.craftpanel.master.database.schema.Servers
import io.craftpanel.master.testServerSpecSync
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

class EnvVarsServiceTest :
    FunSpec({

        val repos = TestRepositories()
        lateinit var gateway: TestAgentGateway
        lateinit var serverId: Uuid

        beforeTest {
            TestDatabase.initIfNeeded()
            TestDatabase.reset()
            gateway = TestAgentGateway()
            val nodeId = transaction {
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

        fun service() = EnvVarsService(repos.serverRepository, repos.envVarsRepository, testServerSpecSync(repos, gateway))

        fun stopCommand(): String = transaction {
            Servers.selectAll().where { Servers.id eq serverId }.first()[Servers.stopCommand]
        }

        fun pending(): Boolean = transaction {
            Servers.selectAll().where { Servers.id eq serverId }.first()[Servers.restartPending]
        }

        fun delivered(): Boolean = transaction {
            Servers.selectAll().where { Servers.id eq serverId }.first()[Servers.specDelivered]
        }

        test("updateStopCommand on a RUNNING server pushes the refreshed spec and flags pending") {
            service().updateStopCommand(serverId, PatchStopCommandRequest("quit"))

            stopCommand() shouldBe "quit"
            gateway.sent.size shouldBe 1
            gateway.sent.single().second.serverDesiredState.spec.stopCommand shouldBe "quit"
            pending() shouldBe true
            delivered() shouldBe true
        }

        test("updateStopCommand on a STOPPED server flags pending without pushing") {
            transaction {
                Servers.update({ Servers.id eq serverId }) {
                    it[Servers.status] = "STOPPED"
                    it[Servers.desiredStatus] = "STOPPED"
                }
            }

            service().updateStopCommand(serverId, PatchStopCommandRequest("quit"))

            stopCommand() shouldBe "quit"
            gateway.sent shouldBe emptyList()
            pending() shouldBe true
            delivered() shouldBe true
        }

        test("updateStopCommand with an unchanged value flags nothing") {
            service().updateStopCommand(serverId, PatchStopCommandRequest("quit"))
            pending() shouldBe true
            transaction {
                Servers.update({ Servers.id eq serverId }) { it[Servers.restartPending] = false }
            }
            gateway.sent.clear()

            service().updateStopCommand(serverId, PatchStopCommandRequest("quit"))

            gateway.sent shouldBe emptyList()
            pending() shouldBe false
        }
    })
