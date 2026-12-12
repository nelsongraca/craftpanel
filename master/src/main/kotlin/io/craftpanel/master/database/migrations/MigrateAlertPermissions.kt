package io.craftpanel.master.database.migrations

import io.craftpanel.master.auth.Permission
import io.craftpanel.master.database.schema.GroupPermissions
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.slf4j.LoggerFactory

private const val LEGACY_ALERT_PERMISSION = "system.alerts"
private const val SERVER_ALERT_PERMISSION = "server.alerts"

/**
 * `system.alerts` was replaced by the scopeable `server.alerts`. Rename existing grants so a group
 * that could manage alerts before the upgrade keeps that access at the same assignment scopes.
 * Idempotent; a group that already has `server.alerts` drops the legacy row instead of colliding on
 * the composite primary key.
 */
fun migrateAlertPermissions() {
    val log = LoggerFactory.getLogger("AlertPermissionMigration")

    val alreadyMigrated = GroupPermissions.selectAll()
        .where { GroupPermissions.permission eq SERVER_ALERT_PERMISSION }
        .map { it[GroupPermissions.groupId].value }
        .toSet()

    if (alreadyMigrated.isNotEmpty()) {
        GroupPermissions.deleteWhere {
            (GroupPermissions.permission eq LEGACY_ALERT_PERMISSION) and (GroupPermissions.groupId inList alreadyMigrated)
        }
    }

    val renamed = GroupPermissions.update({ GroupPermissions.permission eq LEGACY_ALERT_PERMISSION }) {
        it[GroupPermissions.permission] = Permission.SERVER_ALERTS.node
    }
    if (renamed > 0) {
        log.info("Migrated {} legacy system.alerts grant(s) to {}", renamed, SERVER_ALERT_PERMISSION)
    }
}
