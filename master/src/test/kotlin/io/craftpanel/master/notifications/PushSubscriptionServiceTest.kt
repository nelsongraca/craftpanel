package io.craftpanel.master.notifications

import io.craftpanel.master.TestDatabase
import io.craftpanel.master.database.schema.Users
import io.craftpanel.master.service.UnprocessableException
import io.craftpanel.master.service.repo.impl.PushSubscriptionRepositoryImpl
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

class PushSubscriptionServiceTest :
    FunSpec({

        val repository = PushSubscriptionRepositoryImpl()
        val service = PushSubscriptionService(repository)

        beforeTest {
            TestDatabase.initIfNeeded()
            TestDatabase.reset()
        }

        fun createUser(email: String): Uuid = transaction {
            Users.insert {
                it[Users.username] = email.substringBefore('@')
                it[Users.email] = email
                it[Users.passwordHash] = "hash"
                it[Users.isActive] = true
            }[Users.id].value
        }

        fun request(endpoint: String) = PushSubscriptionRequest(
            endpoint = endpoint,
            keys = PushSubscriptionKeys(p256dh = "p256dh-key", auth = "auth-key")
        )

        test("upsert persists a subscription and lists it for the user") {
            val userId = createUser("a@example.com")
            service.upsert(userId, request("https://push.example.com/abc"), "Chrome")

            val subscriptions = service.list(userId)
            subscriptions.size shouldBe 1
            subscriptions[0].userAgent shouldBe "Chrome"
            subscriptions[0].failureCount shouldBe 0
        }

        test("re-registering an endpoint moves it to the new user") {
            val first = createUser("a@example.com")
            val second = createUser("b@example.com")
            val endpoint = "https://push.example.com/abc"
            service.upsert(first, request(endpoint), null)
            service.upsert(second, request(endpoint), null)

            service.list(first).size shouldBe 0
            service.list(second).size shouldBe 1
        }

        test("delete is scoped to the owning user") {
            val owner = createUser("a@example.com")
            val other = createUser("b@example.com")
            val endpoint = "https://push.example.com/abc"
            service.upsert(owner, request(endpoint), null)

            service.delete(other, endpoint)
            service.list(owner).size shouldBe 1

            service.delete(owner, endpoint)
            service.list(owner).size shouldBe 0
        }

        test("rejects non-https endpoints and blank keys") {
            val userId = createUser("a@example.com")
            shouldThrow<UnprocessableException> { service.upsert(userId, request("http://push.example.com/abc"), null) }
            shouldThrow<UnprocessableException> {
                service.upsert(
                    userId,
                    PushSubscriptionRequest("https://push.example.com/abc", PushSubscriptionKeys("", "auth")),
                    null
                )
            }
        }

        test("recordFailure increments and recordSuccess resets") {
            val userId = createUser("a@example.com")
            val endpoint = "https://push.example.com/abc"
            service.upsert(userId, request(endpoint), null)

            repository.recordFailure(endpoint)
            repository.recordFailure(endpoint)
            repository.listByUser(userId).single().failureCount shouldBe 2

            repository.recordSuccess(endpoint)
            repository.listByUser(userId).single().failureCount shouldBe 0
        }
    })
