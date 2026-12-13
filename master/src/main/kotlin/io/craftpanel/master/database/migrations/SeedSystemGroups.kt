package io.craftpanel.master.database.migrations

import io.craftpanel.master.auth.Permission
import io.craftpanel.master.database.schema.GroupPermissions
import io.craftpanel.master.database.schema.Groups
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll

private val systemGroups = mapOf(
    "Super Admin" to listOf("*"),
    "Server Admin" to listOf(
        Permission.SERVER_CREATE, Permission.SERVER_DELETE, Permission.SERVER_START, Permission.SERVER_STOP,
        Permission.SERVER_RESTART, Permission.SERVER_FORCE_STOP, Permission.SERVER_CONFIGURE, Permission.SERVER_FILES, Permission.SERVER_MODS,
        Permission.SERVER_CONSOLE, Permission.SERVER_EXPORT, Permission.SERVER_BACKUP, Permission.SERVER_CRON,
        Permission.SERVER_EXPIRES, Permission.SERVER_DISABLE,
        Permission.SERVER_VIEW, Permission.SERVER_ALERTS, Permission.SERVER_NOTIFICATIONS,
        Permission.NETWORK_VIEW, Permission.NETWORK_CREATE, Permission.NETWORK_CONFIGURE, Permission.NETWORK_DELETE,
        Permission.SYSTEM_GROUPS
    ).map { it.node },
    "Operator" to listOf(
        Permission.SERVER_RESTART,
        Permission.SERVER_CONSOLE,
        Permission.SERVER_VIEW,
        Permission.SERVER_BACKUP
    ).map { it.node },
    "Viewer" to listOf(Permission.SERVER_VIEW.node)
)

fun seedSystemGroups() {
    for ((name, permissions) in systemGroups) {
        val exists = Groups.selectAll()
            .where { Groups.name eq name }
            .firstOrNull() != null
        if (exists) continue

        val groupId = Groups.insert {
            it[Groups.name] = name
            it[Groups.isSystem] = true
        }[Groups.id]

        for (perm in permissions) {
            GroupPermissions.insert {
                it[GroupPermissions.groupId] = groupId
                it[GroupPermissions.permission] = perm
            }
        }
    }

    grantMissingSystemGroupPermission(
        "Server Admin",
        listOf(
            Permission.SERVER_CRON.node,
            Permission.SERVER_DISABLE.node,
            Permission.NETWORK_VIEW.node,
            Permission.NETWORK_CREATE.node,
            Permission.NETWORK_CONFIGURE.node,
            Permission.NETWORK_DELETE.node,
            Permission.SERVER_ALERTS.node,
            Permission.SERVER_NOTIFICATIONS.node,
            Permission.SYSTEM_GROUPS.node
        )
    )
}

private fun grantMissingSystemGroupPermission(groupName: String, nodes: List<String>) {
    val group = Groups.selectAll()
        .where { Groups.name eq groupName and (Groups.isSystem eq true) }
        .firstOrNull() ?: return
    val groupId = group[Groups.id]
    val existing = GroupPermissions.selectAll()
        .where { GroupPermissions.groupId eq groupId }
        .map { it[GroupPermissions.permission] }
        .toSet()
    for (node in nodes) {
        if (node !in existing) {
            GroupPermissions.insert {
                it[GroupPermissions.groupId] = groupId
                it[GroupPermissions.permission] = node
            }
        }
    }
}
