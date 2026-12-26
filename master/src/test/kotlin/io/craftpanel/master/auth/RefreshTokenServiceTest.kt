package io.craftpanel.master.auth

import io.craftpanel.master.TestDatabase
import io.craftpanel.master.database.schema.RefreshTokens
import io.craftpanel.master.database.schema.Users
import io.craftpanel.master.service.repo.impl.UserRepositoryImpl
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.datetime.LocalDateTime
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

class RefreshTokenServiceTest :
    FunSpec({

        val userRepository = UserRepositoryImpl()
        var now = Instant.parse("2026-01-01T00:00:00Z")
        val service = RefreshTokenService(userRepository, now = { now })

        data class StoredToken(val id: Uuid, val revoked: Boolean, val revokedAt: LocalDateTime?, val familyId: Uuid?, val expiresAt: LocalDateTime)

        beforeTest {
            TestDatabase.initIfNeeded()
            TestDatabase.reset()
            now = Instant.parse("2026-01-01T00:00:00Z")
        }

        fun createUser(isActive: Boolean = true): Uuid = transaction {
            Users.insert {
                it[Users.username] = "u-${Uuid.random()}"
                it[Users.email] = "${Uuid.random()}@example.com"
                it[Users.passwordHash] = "hash"
                it[Users.isActive] = isActive
            }[Users.id].value
        }

        fun tokensFor(userId: Uuid): List<StoredToken> = transaction {
            RefreshTokens.selectAll()
                .where { RefreshTokens.userId eq userId }
                .map {
                    StoredToken(
                        id = it[RefreshTokens.id],
                        revoked = it[RefreshTokens.revoked],
                        revokedAt = it[RefreshTokens.revokedAt],
                        familyId = it[RefreshTokens.familyId],
                        expiresAt = it[RefreshTokens.expiresAt]
                    )
                }
        }

        test("issue then rotate revokes the old token and issues a new one in the same family") {
            val userId = createUser()

            val issued = service.issue(userId)
            val rotated = service.rotate(issued.rawToken)
            rotated.shouldNotBeNull()
            rotated.first shouldBe userId
            rotated.second.rawToken shouldNotBe issued.rawToken

            val rows = tokensFor(userId)
            rows shouldHaveSize 2
            val oldRow = rows.single { it.revoked }
            oldRow.revokedAt.shouldNotBeNull()
            val newRow = rows.single { !it.revoked }
            oldRow.familyId.shouldNotBeNull()
            newRow.familyId shouldBe oldRow.familyId
        }

        test("reusing a rotated token within the grace window returns null without revoking the new token") {
            val userId = createUser()
            val issued = service.issue(userId)
            val rotated = service.rotate(issued.rawToken)
            rotated.shouldNotBeNull()

            now = now.plus(10.seconds)
            service.rotate(issued.rawToken).shouldBeNull()

            tokensFor(userId).count { !it.revoked } shouldBe 1
            service.rotate(rotated.second.rawToken).shouldNotBeNull()
        }

        test("reusing a rotated token after the grace window revokes its whole family but not other sessions") {
            val userId = createUser()
            val firstFamilyToken = service.issue(userId)
            val otherSessionToken = service.issue(userId)
            val rotated = service.rotate(firstFamilyToken.rawToken)
            rotated.shouldNotBeNull()

            now = now.plus(31.seconds)
            service.rotate(firstFamilyToken.rawToken).shouldBeNull()

            val rows = tokensFor(userId)
            val families = rows.groupBy { it.familyId }
            families.size shouldBe 2
            families.values.single { it.size == 2 }.all { it.revoked } shouldBe true
            families.values.single { it.size == 1 }.single().revoked shouldBe false
            // The second session's family is untouched.
            service.rotate(otherSessionToken.rawToken).shouldNotBeNull()
        }

        test("expired token is rejected") {
            val userId = createUser()
            val issued = service.issue(userId)

            now = now.plus(31.days)
            service.rotate(issued.rawToken).shouldBeNull()
            tokensFor(userId) shouldHaveSize 1
        }

        test("token for an inactive user is rejected") {
            val userId = createUser()
            val issued = service.issue(userId)
            transaction {
                Users.update({ Users.id eq userId }) {
                    it[Users.isActive] = false
                }
            }

            service.rotate(issued.rawToken).shouldBeNull()
            tokensFor(userId) shouldHaveSize 1
        }

        test("repeated rotations with the newest token keep exactly one active token") {
            val userId = createUser()
            val rawTokens = mutableListOf(service.issue(userId).rawToken)

            repeat(4) {
                val rotated = service.rotate(rawTokens.last())
                rotated.shouldNotBeNull()
                rawTokens += rotated.second.rawToken
            }

            rawTokens.toSet() shouldHaveSize 5
            val rows = tokensFor(userId)
            rows shouldHaveSize 5
            rows.count { !it.revoked } shouldBe 1
            rows.map { it.familyId }
                .toSet() shouldHaveSize 1
            rows.single { !it.revoked }.familyId.shouldNotBeNull()
        }

        test("revokeAllExceptFamily keeps only the current session family active") {
            val userId = createUser()
            val current = service.issue(userId)
            val other = service.issue(userId)

            service.revokeAllExceptFamily(userId, current.familyId)

            service.rotate(current.rawToken).shouldNotBeNull()
            service.rotate(other.rawToken).shouldBeNull()
        }

        test("legacy revoked token without a family falls back to revoking all user tokens") {
            val userId = createUser()
            val legacyRaw = service.issue(userId).rawToken
            val otherRaw = service.issue(userId).rawToken
            transaction {
                RefreshTokens.update({ RefreshTokens.userId eq userId }) {
                    it[RefreshTokens.revoked] = true
                    it[RefreshTokens.revokedAt] = null
                    it[RefreshTokens.familyId] = null
                }
            }

            service.rotate(legacyRaw).shouldBeNull()
            tokensFor(userId).count { !it.revoked } shouldBe 0
            service.rotate(otherRaw).shouldBeNull()
        }
    })
