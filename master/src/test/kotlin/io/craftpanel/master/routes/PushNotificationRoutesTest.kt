package io.craftpanel.master.routes

import io.craftpanel.master.*
import io.craftpanel.master.auth.*
import io.craftpanel.master.config.JwtConfig
import io.craftpanel.master.config.PushConfig
import io.craftpanel.master.crypto.SecretCipher
import io.craftpanel.master.database.schema.Groups
import io.craftpanel.master.database.schema.UserGroupAssignments
import io.craftpanel.master.database.schema.Users
import io.craftpanel.master.notifications.PushSubscriptionService
import io.craftpanel.master.notifications.VapidKeyProvider
import io.craftpanel.master.service.repo.impl.PushSubscriptionRepositoryImpl
import io.craftpanel.master.service.repo.impl.VapidKeyRepositoryImpl
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.call.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

class PushNotificationRoutesTest :
    FunSpec({

        beforeTest {
            TestDatabase.initIfNeeded()
            TestDatabase.reset()
        }

        val jwtManager = JwtManager(
            JwtConfig(
                secret = "test-secret-that-is-at-least-32-characters!!",
                issuer = "craftpanel-test",
                audience = "craftpanel-test",
                expirySeconds = 900
            )
        )

        fun tokenFor(userId: Uuid): String = jwtManager.generate(
            TokenClaims(userId = userId, name = "user", email = "user@example.com", groups = emptyList())
        )

        fun Route.configurePushTest() {
            val repository = PushSubscriptionRepositoryImpl()
            val service = PushSubscriptionService(repository)
            val keys = VapidKeyProvider(PushConfig(), VapidKeyRepositoryImpl(), SecretCipher(ByteArray(32) { 3 }), repository)
            pushNotificationRoutes(service, keys)
        }

        fun createUser(email: String): Uuid = transaction {
            Users.insert {
                it[Users.username] = email.substringBefore('@')
                it[Users.email] = email
                it[Users.passwordHash] = "hash"
                it[Users.isActive] = true
            }[Users.id].value
        }

        fun assignGlobalGroup(userId: Uuid, groupName: String) = transaction {
            val groupId = Groups.selectAll()
                .where { Groups.name eq groupName }
                .first()[Groups.id]
            UserGroupAssignments.insert {
                it[UserGroupAssignments.userId] = userId
                it[UserGroupAssignments.groupId] = groupId
                it[UserGroupAssignments.scopeType] = "GLOBAL"
            }
        }

        fun subscribeBody(endpoint: String = "https://push.example.com/abc") = """{"endpoint":"$endpoint","keys":{"p256dh":"p256dh","auth":"auth"}}"""

        test("rejects unauthenticated requests") {
            testApplication {
                testApp { _ -> configurePushTest() }
                val client = jsonClient()
                client.get("/api/notifications/push/key").status shouldBe HttpStatusCode.Unauthorized
            }
        }

        test("returns the VAPID public key to an authenticated user") {
            testApplication {
                testApp { _ -> configurePushTest() }
                val client = jsonClient()
                val token = tokenFor(createUser("user@example.com"))
                val res = client.get("/api/notifications/push/key") { header("Authorization", "Bearer $token") }
                res.status shouldBe HttpStatusCode.OK
                res.body<JsonObject>()["public_key"]!!.jsonPrimitive.content.length shouldBe 87
            }
        }

        test("registers a subscription and lists only the current user's devices") {
            testApplication {
                testApp { _ -> configurePushTest() }
                val client = jsonClient()
                val first = createUser("a@example.com")
                val second = createUser("b@example.com")
                val firstToken = tokenFor(first)
                val secondToken = tokenFor(second)

                client.post("/api/notifications/push/subscriptions") {
                    header("Authorization", "Bearer $firstToken")
                    contentType(ContentType.Application.Json)
                    setBody(subscribeBody())
                }.status shouldBe HttpStatusCode.NoContent

                val list = client.get("/api/notifications/push/subscriptions") { header("Authorization", "Bearer $firstToken") }
                list.status shouldBe HttpStatusCode.OK
                (list.body<JsonObject>()["subscriptions"] as JsonArray).size shouldBe 1

                val other = client.get("/api/notifications/push/subscriptions") { header("Authorization", "Bearer $secondToken") }
                (other.body<JsonObject>()["subscriptions"] as JsonArray).size shouldBe 0
            }
        }

        test("rejects a non-https endpoint") {
            testApplication {
                testApp { _ -> configurePushTest() }
                val client = jsonClient()
                val token = tokenFor(createUser("user@example.com"))
                val res = client.post("/api/notifications/push/subscriptions") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody(subscribeBody("http://push.example.com/abc"))
                }
                res.status shouldBe HttpStatusCode.UnprocessableEntity
            }
        }

        test("unsubscribe removes the subscription") {
            testApplication {
                testApp { _ -> configurePushTest() }
                val client = jsonClient()
                val token = tokenFor(createUser("user@example.com"))
                client.post("/api/notifications/push/subscriptions") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody(subscribeBody())
                }
                client.delete("/api/notifications/push/subscriptions") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody("""{"endpoint":"https://push.example.com/abc"}""")
                }.status shouldBe HttpStatusCode.NoContent
                (
                    client.get("/api/notifications/push/subscriptions") { header("Authorization", "Bearer $token") }
                        .body<JsonObject>()["subscriptions"] as JsonArray
                    ).size shouldBe 0
            }
        }

        test("a plain user can still receive alerts they are entitled to via their own subscription") {
            // Subscribing requires no special permission: the audience is resolved at send time.
            testApplication {
                testApp { _ -> configurePushTest() }
                val client = jsonClient()
                val userId = createUser("viewer@example.com")
                assignGlobalGroup(userId, "Viewer")
                val token = tokenFor(userId)
                client.post("/api/notifications/push/subscriptions") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody(subscribeBody())
                }.status shouldBe HttpStatusCode.NoContent
            }
        }
    })
