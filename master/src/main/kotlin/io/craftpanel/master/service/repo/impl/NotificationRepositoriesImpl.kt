package io.craftpanel.master.service.repo.impl

import io.craftpanel.master.database.schema.NotificationChannels
import io.craftpanel.master.database.schema.PushSubscriptions
import io.craftpanel.master.database.schema.ServerNetworks
import io.craftpanel.master.database.schema.SystemSettings
import io.craftpanel.master.database.schema.Users
import io.craftpanel.master.notifications.NotificationChannelConfig
import io.craftpanel.master.notifications.NotificationChannelRow
import io.craftpanel.master.notifications.NotificationChannelType
import io.craftpanel.master.notifications.PushSubscriptionRow
import io.craftpanel.master.service.repo.*
import io.craftpanel.master.service.repo.impl.*
import io.craftpanel.master.util.toUtcString
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

private val channelJson = Json { ignoreUnknownKeys = true }

class PushSubscriptionRepositoryImpl : PushSubscriptionRepository {

    override fun upsert(userId: Uuid, endpoint: String, p256dh: String, auth: String, userAgent: String?): PushSubscriptionRow = transaction {
        val now = Clock.System.now()
            .toLocalDateTime(TimeZone.UTC)
        val existing = PushSubscriptions.selectAll()
            .where { PushSubscriptions.endpoint eq endpoint }
            .firstOrNull()
        if (existing == null) {
            PushSubscriptions.insert {
                it[PushSubscriptions.userId] = EntityID(userId, Users)
                it[PushSubscriptions.endpoint] = endpoint
                it[PushSubscriptions.p256dh] = p256dh
                it[PushSubscriptions.auth] = auth
                it[PushSubscriptions.userAgent] = userAgent
                it[PushSubscriptions.lastSeenAt] = now
            }
        } else {
            PushSubscriptions.update({ PushSubscriptions.id eq existing[PushSubscriptions.id] }) {
                it[PushSubscriptions.userId] = EntityID(userId, Users)
                it[PushSubscriptions.p256dh] = p256dh
                it[PushSubscriptions.auth] = auth
                it[PushSubscriptions.userAgent] = userAgent
                it[PushSubscriptions.lastSeenAt] = now
                it[PushSubscriptions.failureCount] = 0
            }
        }
        PushSubscriptions.selectAll()
            .where { PushSubscriptions.endpoint eq endpoint }
            .first()
            .toPushRow()
    }

    override fun deleteByEndpoint(userId: Uuid, endpoint: String): Boolean = transaction {
        PushSubscriptions.deleteWhere {
            (PushSubscriptions.userId eq EntityID(userId, Users)) and (PushSubscriptions.endpoint eq endpoint)
        } > 0
    }

    override fun deleteByEndpoint(endpoint: String) {
        transaction { PushSubscriptions.deleteWhere { PushSubscriptions.endpoint eq endpoint } }
    }

    override fun listByUser(userId: Uuid): List<PushSubscriptionRow> = transaction {
        PushSubscriptions.selectAll()
            .where { PushSubscriptions.userId eq EntityID(userId, Users) }
            .map { it.toPushRow() }
    }

    override fun listAll(): List<PushSubscriptionRow> = transaction {
        PushSubscriptions.selectAll()
            .map { it.toPushRow() }
    }

    override fun recordSuccess(endpoint: String) {
        transaction {
            PushSubscriptions.update({ PushSubscriptions.endpoint eq endpoint }) {
                it[failureCount] = 0
                it[lastSeenAt] = Clock.System.now()
                    .toLocalDateTime(TimeZone.UTC)
            }
        }
    }

    override fun recordFailure(endpoint: String) {
        transaction {
            val row = PushSubscriptions.selectAll()
                .where { PushSubscriptions.endpoint eq endpoint }
                .firstOrNull() ?: return@transaction
            PushSubscriptions.update({ PushSubscriptions.id eq row[PushSubscriptions.id] }) {
                it[failureCount] = row[PushSubscriptions.failureCount] + 1
            }
        }
    }

    override fun deleteAll() {
        transaction { PushSubscriptions.deleteAll() }
    }
}

class NotificationChannelRepositoryImpl : NotificationChannelRepository {

    override fun listByNetwork(networkId: Uuid): List<NotificationChannelRow> = transaction {
        NotificationChannels.selectAll()
            .where { NotificationChannels.networkId eq networkId }
            .orderBy(NotificationChannels.createdAt)
            .map { it.toChannelRow() }
    }

    override fun listEnabledByNetworks(networkIds: List<Uuid>): List<NotificationChannelRow> = transaction {
        if (networkIds.isEmpty()) return@transaction emptyList()
        NotificationChannels.selectAll()
            .where {
                (NotificationChannels.networkId inList networkIds) and (NotificationChannels.enabled eq true)
            }
            .map { it.toChannelRow() }
    }

    override fun findById(id: Uuid): NotificationChannelRow? = transaction {
        NotificationChannels.selectAll()
            .where { NotificationChannels.id eq id }
            .firstOrNull()
            ?.toChannelRow()
    }

    override fun create(
        networkId: Uuid,
        type: NotificationChannelType,
        name: String,
        url: String,
        secretEncrypted: String?,
        config: NotificationChannelConfig,
        includeNodeAlerts: Boolean
    ): NotificationChannelRow = transaction {
        val newId = NotificationChannels.insert {
            it[NotificationChannels.networkId] = EntityID(networkId, ServerNetworks)
            it[NotificationChannels.type] = type.name
            it[NotificationChannels.name] = name
            it[NotificationChannels.url] = url
            it[NotificationChannels.secretEncrypted] = secretEncrypted
            it[NotificationChannels.config] = channelJson.encodeToString(NotificationChannelConfig.serializer(), config)
            it[NotificationChannels.includeNodeAlerts] = includeNodeAlerts
        }[NotificationChannels.id]
        NotificationChannels.selectAll()
            .where { NotificationChannels.id eq newId }
            .first()
            .toChannelRow()
    }

    override fun update(id: Uuid, name: String, url: String, secretEncrypted: String?, config: NotificationChannelConfig, enabled: Boolean, includeNodeAlerts: Boolean): NotificationChannelRow =
        transaction {
            NotificationChannels.update({ NotificationChannels.id eq id }) {
                it[NotificationChannels.name] = name
                it[NotificationChannels.url] = url
                it[NotificationChannels.secretEncrypted] = secretEncrypted
                it[NotificationChannels.config] = channelJson.encodeToString(NotificationChannelConfig.serializer(), config)
                it[NotificationChannels.enabled] = enabled
                it[NotificationChannels.includeNodeAlerts] = includeNodeAlerts
                it[NotificationChannels.lastError] = null
                it[NotificationChannels.updatedAt] = Clock.System.now()
                    .toLocalDateTime(TimeZone.UTC)
            }
            NotificationChannels.selectAll()
                .where { NotificationChannels.id eq id }
                .first()
                .toChannelRow()
        }

    override fun delete(id: Uuid) {
        transaction { NotificationChannels.deleteWhere { NotificationChannels.id eq id } }
    }

    override fun recordSuccess(id: Uuid, at: Instant) {
        transaction {
            NotificationChannels.update({ NotificationChannels.id eq id }) {
                it[lastSuccessAt] = at.toLocalDateTime(TimeZone.UTC)
                it[lastError] = null
            }
        }
    }

    override fun recordFailure(id: Uuid, error: String) {
        transaction {
            NotificationChannels.update({ NotificationChannels.id eq id }) {
                it[lastError] = error.take(2000)
            }
        }
    }
}

class VapidKeyRepositoryImpl : VapidKeyRepository {

    override fun get(key: String): String? = transaction {
        SystemSettings.selectAll()
            .where { SystemSettings.key eq key }
            .firstOrNull()
            ?.get(SystemSettings.value)
    }

    override fun put(key: String, value: String) {
        transaction {
            val existing = SystemSettings.selectAll()
                .where { SystemSettings.key eq key }
                .firstOrNull()
            if (existing == null) {
                SystemSettings.insert {
                    it[SystemSettings.key] = key
                    it[SystemSettings.value] = value
                }
            } else {
                SystemSettings.update({ SystemSettings.key eq key }) {
                    it[SystemSettings.value] = value
                    it[SystemSettings.updatedAt] = Clock.System.now()
                        .toLocalDateTime(TimeZone.UTC)
                }
            }
        }
    }
}

private fun ResultRow.toPushRow() = PushSubscriptionRow(
    id = this[PushSubscriptions.id].value,
    userId = this[PushSubscriptions.userId].value,
    endpoint = this[PushSubscriptions.endpoint],
    p256dh = this[PushSubscriptions.p256dh],
    auth = this[PushSubscriptions.auth],
    userAgent = this[PushSubscriptions.userAgent],
    failureCount = this[PushSubscriptions.failureCount],
    createdAt = this[PushSubscriptions.createdAt].toUtcString(),
    lastSeenAt = this[PushSubscriptions.lastSeenAt].toUtcString()
)

private fun ResultRow.toChannelRow(): NotificationChannelRow {
    val rawConfig = this[NotificationChannels.config]
    val config = if (rawConfig.isNullOrBlank()) {
        NotificationChannelConfig()
    } else {
        runCatching { channelJson.decodeFromString(NotificationChannelConfig.serializer(), rawConfig) }
            .getOrDefault(NotificationChannelConfig())
    }
    return NotificationChannelRow(
        id = this[NotificationChannels.id].value,
        networkId = this[NotificationChannels.networkId].value,
        type = NotificationChannelType.parse(this[NotificationChannels.type]) ?: NotificationChannelType.GENERIC,
        name = this[NotificationChannels.name],
        url = this[NotificationChannels.url],
        secretEncrypted = this[NotificationChannels.secretEncrypted],
        config = config,
        enabled = this[NotificationChannels.enabled],
        includeNodeAlerts = this[NotificationChannels.includeNodeAlerts],
        lastError = this[NotificationChannels.lastError],
        lastSuccessAt = this[NotificationChannels.lastSuccessAt]?.toUtcString()
    )
}
