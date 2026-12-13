package io.craftpanel.master.service.repo

import io.craftpanel.master.auth.ScopeType
import io.craftpanel.master.notifications.NotificationChannelConfig
import io.craftpanel.master.notifications.NotificationChannelRow
import io.craftpanel.master.notifications.NotificationChannelScope
import io.craftpanel.master.notifications.NotificationChannelType
import io.craftpanel.master.notifications.PushSubscriptionRow
import kotlin.time.Instant
import kotlin.uuid.Uuid

interface PushSubscriptionRepository {

    fun upsert(userId: Uuid, endpoint: String, p256dh: String, auth: String, userAgent: String?): PushSubscriptionRow
    fun deleteByEndpoint(userId: Uuid, endpoint: String): Boolean
    fun deleteByEndpoint(endpoint: String)
    fun listByUser(userId: Uuid): List<PushSubscriptionRow>
    fun listAll(): List<PushSubscriptionRow>
    fun recordSuccess(endpoint: String)
    fun recordFailure(endpoint: String)
    fun deleteAll()
}

interface NotificationChannelRepository {

    fun listAll(): List<NotificationChannelRow>
    fun findById(id: Uuid): NotificationChannelRow?
    fun findByIds(ids: List<Uuid>): List<NotificationChannelRow>

    fun create(
        type: NotificationChannelType,
        name: String,
        url: String,
        secretEncrypted: String?,
        config: NotificationChannelConfig,
        enabled: Boolean,
        scopes: List<NotificationChannelScope>
    ): NotificationChannelRow

    fun update(id: Uuid, name: String, url: String, secretEncrypted: String?, config: NotificationChannelConfig, enabled: Boolean, scopes: List<NotificationChannelScope>): NotificationChannelRow

    fun delete(id: Uuid)
    fun recordSuccess(id: Uuid, at: Instant)
    fun recordFailure(id: Uuid, error: String)

    /** Enabled channels whose ownership scopes cover [scopeType]/[scopeId]. */
    fun listEnabledAttachable(scopeType: ScopeType, scopeId: Uuid, networkId: Uuid?): List<NotificationChannelRow>
}

interface AlertThresholdChannelRepository {

    fun listChannelIds(thresholdId: Uuid): List<Uuid>
    fun listChannelIdsByThresholds(thresholdIds: List<Uuid>): Map<Uuid, List<Uuid>>
    fun replaceForThreshold(thresholdId: Uuid, channelIds: List<Uuid>)
    fun deleteForThreshold(thresholdId: Uuid)
}

interface VapidKeyRepository {

    fun get(key: String): String?
    fun put(key: String, value: String)
}
