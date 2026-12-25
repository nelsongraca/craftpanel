package io.craftpanel.master.auth

import io.craftpanel.master.notifications.NotificationChannelScope
import io.craftpanel.master.notifications.NotificationChannelScopeType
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
data class AlertAccess(val globalServerAlerts: Boolean, val serverIds: Set<Uuid>, val nodeAlerts: Boolean) {

    fun any(): Boolean = globalServerAlerts || serverIds.isNotEmpty() || nodeAlerts

    fun canManageServer(serverId: Uuid): Boolean = globalServerAlerts || serverId in serverIds

    fun canRead(scopeType: String, scopeId: Uuid): Boolean = when (scopeType) {
        ScopeType.NODE.name -> nodeAlerts
        ScopeType.SERVER.name -> canManageServer(scopeId)
        else -> false
    }
}

/**
 * Who may create/manage which notification-channel ownership scopes.
 *
 * `server.notifications` is scopeable (GLOBAL / NETWORK / SERVER); `node.notifications` is global.
 * A channel may have multiple scopes, but every scope must be authorized for both creation and
 * later management.
 */
data class ChannelAccess(val allServers: Boolean, val serverIds: Set<Uuid>, val networkIds: Set<Uuid>, val nodeNotifications: Boolean) {

    fun any(): Boolean = allServers || serverIds.isNotEmpty() || networkIds.isNotEmpty() || nodeNotifications

    fun canUseScope(type: NotificationChannelScopeType, id: Uuid?): Boolean = when (type) {
        NotificationChannelScopeType.ALL_SERVERS -> allServers
        NotificationChannelScopeType.NETWORK -> id != null && (allServers || id in networkIds)
        NotificationChannelScopeType.SERVER -> id != null && (allServers || id in serverIds)
        NotificationChannelScopeType.ALL_NODES -> nodeNotifications
        NotificationChannelScopeType.NODE -> id != null && nodeNotifications
    }

    fun canManage(scopes: List<NotificationChannelScope>): Boolean = scopes.isNotEmpty() && scopes.all { canUseScope(it.type, it.id) }
}

/** Derives alert access from the shared visible targets over the cached GrantIndex. */
fun AccessResolver.alertAccess(userId: Uuid): AlertAccess = visibleTargets(userId, Permission.SERVER_ALERTS, Permission.NODE_ALERTS).let { targets ->
    AlertAccess(
        globalServerAlerts = targets.allServers,
        serverIds = targets.serverIds,
        nodeAlerts = targets.allNodes
    )
}

/** Derives notification-channel access from the shared visible targets over the cached GrantIndex. */
fun AccessResolver.channelAccess(userId: Uuid): ChannelAccess = visibleTargets(userId, Permission.SERVER_NOTIFICATIONS, Permission.NODE_NOTIFICATIONS).let { targets ->
    ChannelAccess(
        allServers = targets.allServers,
        serverIds = targets.serverIds,
        networkIds = targets.networkIds,
        nodeNotifications = targets.allNodes
    )
}
