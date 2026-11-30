package io.craftpanel.agent.grpc

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import java.nio.file.Path

/**
 * Apparent-size semantics: the sum of regular file lengths, `du -sb`-style. Allocated size is not
 * representable without native access, so these cases pin what the walk must and must not count.
 */
class DirectoryUsageTest :
    FunSpec({

        lateinit var root: Path

        beforeEach { root = Files.createTempDirectory("dir-usage") }

        afterEach { root.toFile().deleteRecursively() }

        test("sums the size of every regular file in the tree") {
            Files.createDirectories(root.resolve("a/b"))
            Files.write(root.resolve("a/one.bin"), ByteArray(100))
            Files.write(root.resolve("a/b/two.bin"), ByteArray(250))

            DirectoryUsage.apparentBytes(root) shouldBe 350
        }

        test("counts an empty directory as zero") {
            Files.createDirectories(root.resolve("empty"))

            DirectoryUsage.apparentBytes(root) shouldBe 0
        }

        test("does not follow symlinks inside the tree") {
            val outside = Files.createTempDirectory("dir-usage-outside")
            try {
                Files.write(outside.resolve("big.bin"), ByteArray(4096))
                Files.write(root.resolve("small.bin"), ByteArray(10))
                Files.createSymbolicLink(root.resolve("linked.bin"), outside.resolve("big.bin"))

                DirectoryUsage.apparentBytes(root) shouldBe 10
            } finally {
                outside.toFile().deleteRecursively()
            }
        }

        test("counts a hardlinked file once") {
            val original = root.resolve("original.bin")
            Files.write(original, ByteArray(512))
            Files.createLink(root.resolve("alias.bin"), original)

            DirectoryUsage.apparentBytes(root) shouldBe 512
        }

        test("returns null when the directory does not exist") {
            DirectoryUsage.apparentBytes(root.resolve("missing")) shouldBe null
        }

        test("follows a symlinked root but not links inside it") {
            val real = Files.createTempDirectory("dir-usage-real")
            try {
                Files.write(real.resolve("data.bin"), ByteArray(64))
                Files.createSymbolicLink(root.resolve("server"), real)

                DirectoryUsage.apparentBytes(root.resolve("server")) shouldBe 64
            } finally {
                real.toFile().deleteRecursively()
            }
        }

        test("returns null rather than a partial sum when cancelled mid-walk") {
            Files.write(root.resolve("data.bin"), ByteArray(64))

            DirectoryUsage.apparentBytes(root) { true } shouldBe null
        }
    })
