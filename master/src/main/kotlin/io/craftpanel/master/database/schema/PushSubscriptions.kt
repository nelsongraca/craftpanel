package io.craftpanel.master.database.schema

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.dao.id.UuidTable
import org.jetbrains.exposed.v1.datetime.CurrentDateTime
import org.jetbrains.exposed.v1.datetime.datetime

/**
 * One browser/device push subscription. Scoped to a user, not a network: the endpoint belongs to
 * the device, and visibility is resolved per alert at send time. `endpoint` is unique because a
 * browser only ever has one subscription per origin.
 */
object PushSubscriptions : UuidTable("push_subscriptions") {

    val userId = reference("user_id", Users, onDelete = ReferenceOption.CASCADE)
    val endpoint = varchar("endpoint", 1024).uniqueIndex()
    val p256dh = varchar("p256dh", 255)
    val auth = varchar("auth", 255)
    val userAgent = varchar("user_agent", 512).nullable()
    val createdAt = datetime("created_at").defaultExpression(CurrentDateTime)
    val lastSeenAt = datetime("last_seen_at").defaultExpression(CurrentDateTime)
    val failureCount = integer("failure_count").default(0)
}
