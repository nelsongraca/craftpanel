package io.craftpanel.master.auth

import io.craftpanel.master.notifications.NotificationChannelScope
import io.craftpanel.master.notifications.NotificationChannelScopeType
import kotlin.uuid.Uuid

/**
 * Who may create/manage which notification-channel ownership scopes.
 *
 * `server.notifications` is scopeable (GLOBAL / NETWORK / SERVER); `node.notifications` is global.
 * A channel may have multiple scopes, but every scope must be authorized for both creation and
 * later management.
 */
class NotificationChannelAccessResolver(private val accessResolver: AccessResolver) {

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

    fun resolve(userId: Uuid): ChannelAccess {
        val allServers = accessResolver.hasPermission(userId, Permission.SERVER_NOTIFICATIONS)
        val serverIds = if (allServers) {
            emptySet()
        } else {
            accessResolver.serverPermissions(userId, Permission.SERVER_NOTIFICATIONS).keys
        }
        val networkIds = if (allServers) {
            emptySet()
        } else {
            accessResolver.networkPermissions(userId, Permission.SERVER_NOTIFICATIONS).keys
        }
        return ChannelAccess(
            allServers = allServers,
            serverIds = serverIds,
            networkIds = networkIds,
            nodeNotifications = accessResolver.hasPermission(userId, Permission.NODE_NOTIFICATIONS)
        )
    }
}
