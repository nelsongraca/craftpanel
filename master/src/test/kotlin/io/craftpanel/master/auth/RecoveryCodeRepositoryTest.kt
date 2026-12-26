package io.craftpanel.master.auth

import io.craftpanel.master.TestDatabase
import io.craftpanel.master.crypto.SecretCipher
import io.craftpanel.master.database.schema.Users
import io.craftpanel.master.service.repo.impl.RecoveryCodeRepositoryImpl
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

class RecoveryCodeRepositoryTest :
    FunSpec({

        val repository = RecoveryCodeRepositoryImpl()
        val totpService = TotpService(SecretCipher(ByteArray(32) { 0x42 }))

        beforeTest {
            TestDatabase.initIfNeeded()
            TestDatabase.reset()
        }

        fun createUser(): Uuid = transaction {
            Users.insert {
                it[Users.username] = "recovery-user-${Uuid.random()}"
                it[Users.email] = "recovery-${Uuid.random()}@example.com"
                it[Users.passwordHash] = "hash"
                it[Users.isActive] = true
            }[Users.id].value
        }

        test("HMAC-hashed recovery code consumes exactly once") {
            val userId = createUser()
            val hash = totpService.hashRecoveryCode("12345678")
            repository.insert(userId, listOf(hash))

            repository.consumeCode(userId, listOf(hash)) shouldBe true
            repository.consumeCode(userId, listOf(hash)) shouldBe false
            repository.countRemaining(userId) shouldBe 0
        }

        test("legacy SHA-256 hash still consumes via the fallback hash list") {
            val userId = createUser()
            val legacyHash = totpService.hashLegacyRecoveryCode("87654321")
            repository.insert(userId, listOf(legacyHash))

            val hashes = listOf(totpService.hashRecoveryCode("87654321"), legacyHash)
            repository.consumeCode(userId, hashes) shouldBe true
            repository.consumeCode(userId, hashes) shouldBe false
        }

        test("wrong code does not consume anything") {
            val userId = createUser()
            val hash = totpService.hashRecoveryCode("12345678")
            repository.insert(userId, listOf(hash))

            repository.consumeCode(userId, listOf(totpService.hashRecoveryCode("00000000"))) shouldBe false
            repository.countRemaining(userId) shouldBe 1
        }

        test("concurrent consumption of the same code succeeds for exactly one caller") {
            val userId = createUser()
            val hash = totpService.hashRecoveryCode("12345678")
            repository.insert(userId, listOf(hash))

            val executor = Executors.newFixedThreadPool(2)
            val ready = CountDownLatch(2)
            val start = CountDownLatch(1)
            try {
                val futures = List(2) {
                    executor.submit<Boolean> {
                        ready.countDown()
                        start.await()
                        repository.consumeCode(userId, listOf(hash))
                    }
                }
                ready.await(10, TimeUnit.SECONDS)
                start.countDown()
                val results = futures.map { it.get(10, TimeUnit.SECONDS) }
                results.count { it } shouldBe 1
            } finally {
                executor.shutdownNow()
            }
            repository.countRemaining(userId) shouldBe 0
        }
    })
