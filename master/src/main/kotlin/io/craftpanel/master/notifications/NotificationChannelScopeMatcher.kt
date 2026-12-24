package io.craftpanel.master.notifications

import kotlin.uuid.Uuid

/** A server or node a notification channel can cover. */
sealed interface ChannelTarget {
    data class Server(val serverId: Uuid, val networkId: Uuid?) : ChannelTarget

    data class Node(val nodeId: Uuid) : ChannelTarget
}

/**
 * The one rule for "do this channel's ownership scopes cover this alert target?". Both threshold
 * attachment validation and the attachable-channel listing call this, so the two cannot drift.
 */
object NotificationChannelScopeMatcher {

    fun covers(scopes: List<NotificationChannelScope>, target: ChannelTarget): Boolean = scopes.any { scope ->
        when (target) {
            is ChannelTarget.Server -> when (scope.type) {
                NotificationChannelScopeType.ALL_SERVERS -> true
                NotificationChannelScopeType.NETWORK -> target.networkId != null && scope.id == target.networkId
                NotificationChannelScopeType.SERVER -> scope.id == target.serverId
                else -> false
            }

            is ChannelTarget.Node -> when (scope.type) {
                NotificationChannelScopeType.ALL_NODES -> true
                NotificationChannelScopeType.NODE -> scope.id == target.nodeId
                else -> false
            }
        }
    }
}
