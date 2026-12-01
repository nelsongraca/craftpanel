package io.craftpanel.agent.docker

import com.github.dockerjava.api.DockerClient
import com.github.dockerjava.api.command.InspectImageCmd
import com.github.dockerjava.api.command.PullImageCmd
import com.github.dockerjava.api.command.PullImageResultCallback
import com.github.dockerjava.api.exception.NotFoundException
import io.kotest.assertions.throwables.shouldNotThrow
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.time.Instant
import java.time.temporal.ChronoUnit

class DockerContainerManagerTest :
    FunSpec({

        fun manager(docker: DockerClient, pullTimes: ImagePullTimes = ImagePullTimes(file = null)) = DockerContainerManager(
            docker,
            WatcherGate(),
            pullTimes = pullTimes,
            // No sleeping between attempts in tests.
            pullRetryDelayMs = 0
        )

        fun imageAbsent(docker: DockerClient) {
            every { docker.inspectImageCmd(any()) } throws NotFoundException("absent")
        }

        fun imagePresent(docker: DockerClient) {
            every { docker.inspectImageCmd(any()) } returns mockk<InspectImageCmd>(relaxed = true)
        }

        /** Pull command whose exec always fails. */
        fun failingPull(docker: DockerClient): PullImageCmd {
            val pullCmd = mockk<PullImageCmd>(relaxed = true)
            every { docker.pullImageCmd(any()) } returns pullCmd
            every { pullCmd.exec(any<PullImageResultCallback>()) } throws RuntimeException("registry unavailable")
            return pullCmd
        }

        /** Pull command whose exec succeeds on every attempt. */
        fun succeedingPull(docker: DockerClient): PullImageCmd {
            val pullCmd = mockk<PullImageCmd>(relaxed = true)
            every { docker.pullImageCmd(any()) } returns pullCmd
            every { pullCmd.exec(any<PullImageResultCallback>()) } returns mockk<PullImageResultCallback>(relaxed = true)
            return pullCmd
        }

        test("pulls an untagged reference with an explicit latest tag") {
            val docker = mockk<DockerClient>()
            imageAbsent(docker)
            val pullCmd = succeedingPull(docker)

            manager(docker).pullImage("alpine")

            verify(exactly = 1) { docker.pullImageCmd("alpine:latest") }
            verify(exactly = 1) { pullCmd.exec(any<PullImageResultCallback>()) }
        }

        test("skips the pull when the locally recorded copy is younger than the max age") {
            var now = Instant.parse("2026-12-01T10:00:00Z")
            val pullTimes = ImagePullTimes(file = null) { now }
            pullTimes.record("alpine:latest")
            now = now.plus(1, ChronoUnit.HOURS)

            val docker = mockk<DockerClient>()
            imagePresent(docker)

            manager(docker, pullTimes).pullImage("alpine")

            verify(exactly = 0) { docker.pullImageCmd(any()) }
        }

        test("pulls again once the recorded copy is older than the max age") {
            var now = Instant.parse("2026-12-01T10:00:00Z")
            val pullTimes = ImagePullTimes(file = null) { now }
            pullTimes.record("alpine:latest")
            now = now.plus(25, ChronoUnit.HOURS)

            val docker = mockk<DockerClient>()
            imagePresent(docker)
            succeedingPull(docker)

            manager(docker, pullTimes).pullImage("alpine")

            verify(exactly = 1) { docker.pullImageCmd("alpine:latest") }
        }

        test("pulls when the image exists but this node never recorded a pull") {
            val docker = mockk<DockerClient>()
            imagePresent(docker)
            succeedingPull(docker)

            manager(docker).pullImage("alpine")

            verify(exactly = 1) { docker.pullImageCmd("alpine:latest") }
        }

        test("retries once and succeeds after a transient failure") {
            val docker = mockk<DockerClient>()
            imageAbsent(docker)
            val pullCmd = mockk<PullImageCmd>(relaxed = true)
            val callback = mockk<PullImageResultCallback>(relaxed = true)
            var calls = 0
            every { docker.pullImageCmd("alpine:latest") } returns pullCmd
            every { pullCmd.exec(any<PullImageResultCallback>()) } answers {
                calls++
                if (calls == 1) throw RuntimeException("blip")
                callback
            }
            val pullTimes = ImagePullTimes(file = null)

            shouldNotThrow<IllegalStateException> { manager(docker, pullTimes).pullImage("alpine") }

            calls shouldBe 2
            pullTimes.lastPulled("alpine:latest") shouldNotBe null
        }

        test("throws when the pull fails and no local copy exists") {
            val docker = mockk<DockerClient>()
            imageAbsent(docker)
            val pullCmd = failingPull(docker)

            val ex = shouldThrow<IllegalStateException> { manager(docker).pullImage("alpine") }

            ex.message shouldContain "alpine:latest"
            ex.message shouldContain "2 pull attempts"
            verify(exactly = 2) { pullCmd.exec(any<PullImageResultCallback>()) }
        }

        test("keeps running on the local copy when the pull fails") {
            val docker = mockk<DockerClient>()
            imagePresent(docker)
            val pullCmd = failingPull(docker)

            shouldNotThrow<IllegalStateException> { manager(docker).pullImage("alpine") }

            verify(exactly = 2) { pullCmd.exec(any<PullImageResultCallback>()) }
        }

        test("refreshImage never throws and records a successful pull") {
            val failingDocker = mockk<DockerClient>()
            failingPull(failingDocker)

            shouldNotThrow<IllegalStateException> { manager(failingDocker).refreshImage("alpine") }

            val docker = mockk<DockerClient>()
            succeedingPull(docker)
            val pullTimes = ImagePullTimes(file = null)

            manager(docker, pullTimes).refreshImage("alpine")

            pullTimes.lastPulled("alpine:latest") shouldNotBe null
        }
    })
