package io.craftpanel.master.auth

import io.craftpanel.master.notifications.NotificationChannelScope
import kotlin.uuid.Uuid

/**
 * Resolves a caller's notification-channel management permissions over their notification grants.
 * Kept as a dedicated seam so threshold attachment, attachable listing, and channel management all
 * authorize scopes through the same rule.
 */
class NotificationChannelAccessResolver(private val accessResolver: AccessResolver) {

    fun resolve(userId: Uuid): ChannelAccess = accessResolver.channelAccess(userId)

    fun canUseScope(userId: Uuid, scope: NotificationChannelScope): Boolean = resolve(userId).canUseScope(scope.type, scope.id)
}
