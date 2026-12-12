package io.craftpanel.master.service.repo

import io.craftpanel.master.notifications.NotificationChannelConfig
import io.craftpanel.master.notifications.NotificationChannelRow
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

    fun listByNetwork(networkId: Uuid): List<NotificationChannelRow>
    fun listEnabledByNetworks(networkIds: List<Uuid>): List<NotificationChannelRow>
    fun findById(id: Uuid): NotificationChannelRow?
    fun create(
        networkId: Uuid,
        type: NotificationChannelType,
        name: String,
        url: String,
        secretEncrypted: String?,
        config: NotificationChannelConfig,
        includeNodeAlerts: Boolean
    ): NotificationChannelRow

    fun update(id: Uuid, name: String, url: String, secretEncrypted: String?, config: NotificationChannelConfig, enabled: Boolean, includeNodeAlerts: Boolean): NotificationChannelRow

    fun delete(id: Uuid)
    fun recordSuccess(id: Uuid, at: Instant)
    fun recordFailure(id: Uuid, error: String)
}

interface VapidKeyRepository {

    fun get(key: String): String?
    fun put(key: String, value: String)
}
