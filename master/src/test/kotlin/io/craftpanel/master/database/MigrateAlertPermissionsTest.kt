package io.craftpanel.master.database

import io.craftpanel.master.TestDatabase
import io.craftpanel.master.database.migrations.migrateAlertPermissions
import io.craftpanel.master.database.schema.GroupPermissions
import io.craftpanel.master.database.schema.Groups
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

class MigrateAlertPermissionsTest :
    FunSpec({

        beforeTest {
            TestDatabase.initIfNeeded()
            TestDatabase.reset()
        }

        fun createGroup(): Uuid = transaction {
            Groups.insert {
                it[Groups.name] = "legacy-${Uuid.random()}"
                it[Groups.isSystem] = false
            }[Groups.id].value
        }

        fun grant(groupId: Uuid, permission: String) = transaction {
            GroupPermissions.insert {
                it[GroupPermissions.groupId] = groupId
                it[GroupPermissions.permission] = permission
            }
        }

        fun permissions(groupId: Uuid): Set<String> = transaction {
            GroupPermissions.selectAll()
                .where { GroupPermissions.groupId eq groupId }
                .map { it[GroupPermissions.permission] }
                .toSet()
        }

        test("renames system.alerts to server.alerts") {
            val groupId = createGroup()
            grant(groupId, "system.alerts")

            transaction { migrateAlertPermissions() }

            permissions(groupId) shouldBe setOf("server.alerts")
        }

        test("drops the legacy row when the group already has server.alerts") {
            val groupId = createGroup()
            grant(groupId, "system.alerts")
            grant(groupId, "server.alerts")

            transaction { migrateAlertPermissions() }

            permissions(groupId) shouldBe setOf("server.alerts")
        }

        test("is a no-op when there are no legacy grants") {
            val groupId = createGroup()
            grant(groupId, "server.view")

            transaction { migrateAlertPermissions() }

            permissions(groupId) shouldBe setOf("server.view")
        }
    })
