package io.craftpanel.agent.docker

import io.craftpanel.agent.runtime.OutboundSink
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking

class TraefikProvisionerTest :
    FunSpec({

        test("traefikArgs configures the plain-HTTP bedrock entrypoint and managed docker provider") {
            val args = TraefikProvisioner.traefikArgs(19132, "warn")

            args shouldBe listOf(
                "--entrypoints.bedrock.address=:19132",
                "--providers.docker=true",
                "--providers.docker.exposedbydefault=false",
                "--providers.docker.constraints=Label(`craftpanel.managed`,`true`)",
                "--api=false",
                "--log.level=warn"
            )
        }

        context("traefikContainerDrift") {
            val goodCmd = TraefikProvisioner.traefikArgs(19132, "warn")

            test("no drift when args, socket group and image all match") {
                traefikContainerDrift(
                    cmd = goodCmd,
                    groupAdd = listOf("48"),
                    containerImage = "traefik:v3",
                    expectedImage = "traefik:v3",
                    socketGid = "48",
                    expectedHttpPort = 19132
                ) shouldBe emptyList()
            }

            test("flags a changed listening port") {
                traefikContainerDrift(
                    cmd = goodCmd,
                    groupAdd = listOf("48"),
                    containerImage = "traefik:v3",
                    expectedImage = "traefik:v3",
                    socketGid = "48",
                    expectedHttpPort = 19133
                ) shouldBe listOf("entrypoint")
            }

            test("flags a missing docker provider configuration") {
                traefikContainerDrift(
                    cmd = goodCmd.filterNot { it.startsWith("--providers.docker") },
                    groupAdd = listOf("48"),
                    containerImage = "traefik:v3",
                    expectedImage = "traefik:v3",
                    socketGid = "48",
                    expectedHttpPort = 19132
                ) shouldBe listOf("dockerProvider")
            }

            test("flags a configured log level change") {
                traefikContainerDrift(
                    cmd = goodCmd,
                    groupAdd = listOf("48"),
                    containerImage = "traefik:v3",
                    expectedImage = "traefik:v3",
                    socketGid = "48",
                    expectedHttpPort = 19132,
                    expectedLogLevel = "debug"
                ) shouldBe listOf("logLevel")
            }

            test("flags a missing socket group and changed image together") {
                traefikContainerDrift(
                    cmd = goodCmd,
                    groupAdd = null,
                    containerImage = "traefik:v2",
                    expectedImage = "traefik:v3",
                    socketGid = "48",
                    expectedHttpPort = 19132
                ) shouldBe listOf("socketGroup", "image")
            }
        }

        context("traefikLabels") {
            test("builds a Host OR rule from the shared hostname list") {
                val labels = traefikLabels(
                    serverId = "abc",
                    publicHostname = "play.example.com, alt.example.com,play.example.com",
                    signallingPort = 19132,
                    dockerNetwork = "craftpanel-server-1"
                )

                labels["traefik.enable"] shouldBe "true"
                labels["traefik.http.routers.srv-abc.entrypoints"] shouldBe "bedrock"
                labels["traefik.http.routers.srv-abc.rule"] shouldBe "Host(`play.example.com`) || Host(`alt.example.com`)"
                labels["traefik.http.routers.srv-abc.service"] shouldBe "srv-abc"
                labels["traefik.http.services.srv-abc.loadbalancer.server.port"] shouldBe "19132"
                labels["traefik.docker.network"] shouldBe "craftpanel-server-1"
            }

            test("emits no labels without a hostname or signalling port") {
                traefikLabels("abc", "", 19132) shouldBe emptyMap()
                traefikLabels("abc", "play.example.com", 0) shouldBe emptyMap()
            }

            test("omits the docker network label when no network is supplied") {
                val labels = traefikLabels("abc", "play.example.com", 19132)
                labels shouldNotContainKey "traefik.docker.network"
            }
        }

        test("traefikImageUpdateAvailable only reports when both ids are known and differ") {
            traefikImageUpdateAvailable("sha256:old", "sha256:new") shouldBe true
            traefikImageUpdateAvailable("sha256:same", "sha256:same") shouldBe false
            traefikImageUpdateAvailable(null, "sha256:new") shouldBe false
        }

        test("supervisor publishes status with the configured port and disabled stays silent") {
            val provisioner = mockk<TraefikProvisioner>(relaxed = true)
            every { provisioner.ensureRunning() } returns false
            every { provisioner.updateAvailable } returns true
            every { provisioner.httpPort } returns 19132
            val out = mockk<OutboundSink>(relaxed = true)
            val supervisor = TraefikSupervisor(provisioner, mockk(relaxed = true), enabled = true, out = out)

            runBlocking { supervisor.ensureReady() }

            supervisor.isRunning.shouldBeTrue()
            supervisor.updateAvailable.shouldBeTrue()
            verify { out.tryTraefikStatus(true, true, 19132) }

            val disabledProvisioner = mockk<TraefikProvisioner>(relaxed = true)
            val disabled = TraefikSupervisor(disabledProvisioner, mockk(relaxed = true), enabled = false)
            runBlocking { disabled.ensureReady() }
            disabled.updateAvailable.shouldBeFalse()
            verify(exactly = 0) { disabledProvisioner.ensureRunning() }
        }
    })
