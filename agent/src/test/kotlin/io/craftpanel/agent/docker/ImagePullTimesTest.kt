package io.craftpanel.agent.docker

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

class ImagePullTimesTest :
    FunSpec({

        test("records and reloads pull timestamps") {
            val dir = Files.createTempDirectory("image-pull-times")
            try {
                val file = dir.resolve("image-pulls.properties")
                val pulledAt = Instant.parse("2026-12-01T10:00:00Z")
                ImagePullTimes(file) { pulledAt }.record("alpine:latest")

                ImagePullTimes(file).lastPulled("alpine:latest") shouldBe pulledAt
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("reports the age of a recorded pull against its own clock") {
            var now = Instant.parse("2026-12-01T10:00:00Z")
            val times = ImagePullTimes(file = null) { now }
            times.record("alpine:latest")

            now = now.plus(3, ChronoUnit.HOURS)

            times.age("alpine:latest") shouldBe Duration.ofHours(3)
        }

        test("has no age for an image this node never pulled") {
            ImagePullTimes(file = null).age("alpine:latest") shouldBe null
        }

        test("ignores a corrupt state file and keeps working") {
            val dir = Files.createTempDirectory("image-pull-times-corrupt")
            try {
                val file = dir.resolve("image-pulls.properties")
                Files.writeString(file, "not = [a properties file\n")

                val times = ImagePullTimes(file)
                times.lastPulled("alpine:latest") shouldBe null

                times.record("alpine:latest")

                times.lastPulled("alpine:latest") shouldNotBe null
                ImagePullTimes(file).lastPulled("alpine:latest") shouldNotBe null
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("keeps an in-memory instance off the filesystem") {
            val dir = Files.createTempDirectory("image-pull-times-memory")
            try {
                ImagePullTimes(file = null).record("alpine:latest")

                Files.list(dir).use { it.count() } shouldBe 0
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
