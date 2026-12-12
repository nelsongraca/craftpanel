package io.craftpanel.master.auth

import kotlin.uuid.Uuid

/**
 * Alert access is split by domain:
 * - `server.alerts` is scopeable (GLOBAL / NETWORK / SERVER) and governs server alert
 *   visibility, management, and delivery.
 * - `node.alerts` is global and governs node alert visibility, management, and delivery.
 *
 * This deliberately does not reuse `system.nodes`: managing a node and being alerted about it are
 * separate concerns.
 */
object AlertAccessResolver {

    data class AlertAccess(val globalServerAlerts: Boolean, val serverIds: Set<Uuid>, val nodeAlerts: Boolean) {

        fun any(): Boolean = globalServerAlerts || serverIds.isNotEmpty() || nodeAlerts

        fun canManageServer(serverId: Uuid): Boolean = globalServerAlerts || serverId in serverIds

        fun canRead(scopeType: String, scopeId: Uuid): Boolean = when (scopeType) {
            ScopeType.NODE.name -> nodeAlerts
            ScopeType.SERVER.name -> canManageServer(scopeId)
            else -> false
        }
    }

    fun resolve(userId: Uuid): AlertAccess {
        val globalServerAlerts = PermissionResolver.hasPermission(userId, Permission.SERVER_ALERTS)
        val serverIds = if (globalServerAlerts) {
            emptySet()
        } else {
            PermissionResolver.serverPermissions(userId, Permission.SERVER_ALERTS).keys
        }
        return AlertAccess(
            globalServerAlerts = globalServerAlerts,
            serverIds = serverIds,
            nodeAlerts = PermissionResolver.hasPermission(userId, Permission.NODE_ALERTS)
        )
    }
}
