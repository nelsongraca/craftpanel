package io.craftpanel.master.notifications

import io.craftpanel.master.TestDatabase
import io.craftpanel.master.auth.ScopeType
import io.craftpanel.master.database.schema.GroupPermissions
import io.craftpanel.master.database.schema.Groups
import io.craftpanel.master.database.schema.UserGroupAssignments
import io.craftpanel.master.database.schema.Users
import io.craftpanel.master.service.repo.impl.PushSubscriptionRepositoryImpl
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

class AlertAudienceResolverTest :
    FunSpec({

        val repository = PushSubscriptionRepositoryImpl()
        val resolver = AlertAudienceResolver(repository)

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

        fun assignGlobalNodeAlertPermission(userId: Uuid) {
            val groupId = transaction {
                val id = Groups.insert {
                    it[Groups.name] = "Node Alert Admin ${Uuid.random()}"
                    it[Groups.isSystem] = false
                }[Groups.id]
                GroupPermissions.insert {
                    it[GroupPermissions.groupId] = id
                    it[GroupPermissions.permission] = "node.alerts"
                }
                id
            }
            transaction {
                UserGroupAssignments.insert {
                    it[UserGroupAssignments.userId] = userId
                    it[UserGroupAssignments.groupId] = groupId
                    it[UserGroupAssignments.scopeType] = "GLOBAL"
                }
            }
        }

        fun subscribe(userId: Uuid) = repository.upsert(
            userId = userId,
            endpoint = "https://push.example.com/$userId",
            p256dh = "p256dh",
            auth = "auth",
            userAgent = null
        )

        fun notification(scope: ScopeType, scopeId: Uuid = Uuid.random(), networkId: Uuid? = null) = AlertNotification(
            eventId = "e1",
            thresholdId = "t1",
            scope = scope,
            scopeId = scopeId,
            scopeLabel = scope.name,
            targetName = "target",
            networkId = networkId,
            networkName = null,
            metric = "cpu_percent",
            message = "high cpu",
            firedAt = "2026-01-01T00:00:00Z",
            resolvedAt = null,
            urlPath = "/alerts"
        )

        test("server alerts reach users with server.alerts, not plain viewers") {
            val serverAdmin = createUser("admin@example.com")
            val operator = createUser("operator@example.com")
            assignGlobalGroup(serverAdmin, "Server Admin")
            assignGlobalGroup(operator, "Operator")
            subscribe(serverAdmin)
            subscribe(operator)

            resolver.resolve(notification(ScopeType.SERVER)).map { it.userId } shouldContainExactlyInAnyOrder listOf(serverAdmin)
        }

        test("node alerts reach node.alerts holders but not server admins") {
            val serverAdmin = createUser("admin@example.com")
            val nodeAdmin = createUser("node@example.com")
            assignGlobalGroup(serverAdmin, "Server Admin")
            assignGlobalNodeAlertPermission(nodeAdmin)
            subscribe(serverAdmin)
            subscribe(nodeAdmin)

            resolver.resolve(notification(ScopeType.NODE)).map { it.userId } shouldContainExactlyInAnyOrder listOf(nodeAdmin)
        }

        test("a user without a matching permission receives nothing") {
            val viewer = createUser("viewer@example.com")
            assignGlobalGroup(viewer, "Viewer")
            subscribe(viewer)

            resolver.resolve(notification(ScopeType.SERVER)).size shouldBe 0
            resolver.resolve(notification(ScopeType.NODE)).size shouldBe 0
        }
    })
