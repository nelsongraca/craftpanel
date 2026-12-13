package io.craftpanel.master.database.schema

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.dao.id.UuidTable

/**
 * Ownership/attachment boundaries for a [NotificationChannels] row. A channel may have several
 * scopes; it can be attached to a threshold when any scope covers that threshold, and it may only
 * be managed by a user who holds the notification permission for every scope.
 */
object NotificationChannelScopes : UuidTable("notification_channel_scopes") {

    val channelId = reference("channel_id", NotificationChannels, onDelete = ReferenceOption.CASCADE)
    val scopeType = varchar("scope_type", 16)

    // Null for ALL_SERVERS / ALL_NODES; network/server/node UUID otherwise.
    val scopeId = uuid("scope_id").nullable()

    init {
        index(false, channelId)
        index(false, scopeType, scopeId)
    }
}
