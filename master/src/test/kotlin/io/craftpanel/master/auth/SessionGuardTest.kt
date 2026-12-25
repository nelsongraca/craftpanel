package io.craftpanel.master.auth

import io.craftpanel.master.service.UnauthorizedException
import io.craftpanel.master.service.repo.FakeUserRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.uuid.Uuid

class SessionGuardTest :
    FunSpec({
        fun futureExpiry(): String = Clock.System.now().plus(1.hours).toString()
        fun pastExpiry(): String = Clock.System.now().minus(1.hours).toString()

        test("active user without session family is allowed") {
            val repo = FakeUserRepository()
            val user = repo.addUser("alice", "alice@example.com")
            val session = SessionGuard(repo).requireSession(user.id, null)
            session shouldBe SessionUser(user.id, mustChangePassword = false)
        }

        test("missing user is rejected") {
            val repo = FakeUserRepository()
            shouldThrow<UnauthorizedException> {
                SessionGuard(repo).requireSession(Uuid.random(), null)
            }
        }

        test("inactive user is rejected") {
            val repo = FakeUserRepository()
            val user = repo.addUser("alice", "alice@example.com", isActive = false)
            shouldThrow<UnauthorizedException> {
                SessionGuard(repo).requireSession(user.id, null)
            }
        }

        test("must_change_password is returned") {
            val repo = FakeUserRepository()
            val user = repo.addUser("alice", "alice@example.com")
            repo.setMustChangePassword(user.id, true)
            val session = SessionGuard(repo).requireSession(user.id, null)
            session.mustChangePassword shouldBe true
        }

        test("session family with an active refresh token passes") {
            val repo = FakeUserRepository()
            val user = repo.addUser("alice", "alice@example.com")
            val familyId = Uuid.random()
            repo.addRefreshToken(user.id, "hash-active", futureExpiry(), revoked = false, familyId = familyId)
            val session = SessionGuard(repo).requireSession(user.id, familyId)
            session.userId shouldBe user.id
        }

        test("revoked refresh token family is rejected") {
            val repo = FakeUserRepository()
            val user = repo.addUser("alice", "alice@example.com")
            val familyId = Uuid.random()
            repo.addRefreshToken(user.id, "hash-revoked", futureExpiry(), revoked = true, familyId = familyId)
            shouldThrow<UnauthorizedException> {
                SessionGuard(repo).requireSession(user.id, familyId)
            }
        }

        test("expired refresh token family is rejected") {
            val repo = FakeUserRepository()
            val user = repo.addUser("alice", "alice@example.com")
            val familyId = Uuid.random()
            repo.addRefreshToken(user.id, "hash-expired", pastExpiry(), revoked = false, familyId = familyId)
            shouldThrow<UnauthorizedException> {
                SessionGuard(repo).requireSession(user.id, familyId)
            }
        }

        test("null session family skips the family check") {
            val repo = FakeUserRepository()
            val user = repo.addUser("alice", "alice@example.com")
            val session = SessionGuard(repo).requireSession(user.id, null)
            session.userId shouldBe user.id
        }
    })
