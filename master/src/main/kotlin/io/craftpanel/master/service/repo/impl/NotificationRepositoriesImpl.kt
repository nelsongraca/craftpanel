package io.craftpanel.master.service.repo.impl

import io.craftpanel.master.auth.ScopeType
import io.craftpanel.master.database.schema.AlertThresholdChannels
import io.craftpanel.master.database.schema.AlertThresholds
import io.craftpanel.master.database.schema.NotificationChannelScopes
import io.craftpanel.master.database.schema.NotificationChannels
import io.craftpanel.master.database.schema.PushSubscriptions
import io.craftpanel.master.database.schema.SystemSettings
import io.craftpanel.master.database.schema.Users
import io.craftpanel.master.notifications.NotificationChannelConfig
import io.craftpanel.master.notifications.NotificationChannelRow
import io.craftpanel.master.notifications.NotificationChannelScope
import io.craftpanel.master.notifications.NotificationChannelScopeType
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

    override fun listAll(): List<NotificationChannelRow> = transaction {
        loadChannels(
            NotificationChannels.selectAll()
                .orderBy(NotificationChannels.name)
                .toList()
        )
    }

    override fun findById(id: Uuid): NotificationChannelRow? = transaction {
        loadChannel(id)
    }

    override fun findByIds(ids: List<Uuid>): List<NotificationChannelRow> = transaction {
        if (ids.isEmpty()) return@transaction emptyList()
        loadChannels(
            NotificationChannels.selectAll()
                .where { NotificationChannels.id inList ids }
                .toList()
        )
    }

    override fun create(
        type: NotificationChannelType,
        name: String,
        url: String,
        secretEncrypted: String?,
        config: NotificationChannelConfig,
        enabled: Boolean,
        scopes: List<NotificationChannelScope>
    ): NotificationChannelRow = transaction {
        val newId = NotificationChannels.insert {
            it[NotificationChannels.type] = type.name
            it[NotificationChannels.name] = name
            it[NotificationChannels.url] = url
            it[NotificationChannels.secretEncrypted] = secretEncrypted
            it[NotificationChannels.config] = channelJson.encodeToString(NotificationChannelConfig.serializer(), config)
            it[NotificationChannels.enabled] = enabled
        }[NotificationChannels.id].value
        replaceScopes(newId, scopes)
        loadChannel(newId)!!
    }

    override fun update(
        id: Uuid,
        name: String,
        url: String,
        secretEncrypted: String?,
        config: NotificationChannelConfig,
        enabled: Boolean,
        scopes: List<NotificationChannelScope>
    ): NotificationChannelRow = transaction {
        NotificationChannels.update({ NotificationChannels.id eq id }) {
            it[NotificationChannels.name] = name
            it[NotificationChannels.url] = url
            it[NotificationChannels.secretEncrypted] = secretEncrypted
            it[NotificationChannels.config] = channelJson.encodeToString(NotificationChannelConfig.serializer(), config)
            it[NotificationChannels.enabled] = enabled
            it[NotificationChannels.lastError] = null
            it[NotificationChannels.updatedAt] = Clock.System.now()
                .toLocalDateTime(TimeZone.UTC)
        }
        replaceScopes(id, scopes)
        loadChannel(id)!!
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

    override fun listEnabledAttachable(scopeType: ScopeType, scopeId: Uuid, networkId: Uuid?): List<NotificationChannelRow> = transaction {
        val conditions = mutableListOf<Op<Boolean>>()
        when (scopeType) {
            ScopeType.SERVER -> {
                conditions += NotificationChannelScopes.scopeType eq NotificationChannelScopeType.ALL_SERVERS.name
                networkId?.let {
                    conditions += (NotificationChannelScopes.scopeType eq NotificationChannelScopeType.NETWORK.name) and
                        (NotificationChannelScopes.scopeId eq it)
                }
                conditions += (NotificationChannelScopes.scopeType eq NotificationChannelScopeType.SERVER.name) and
                    (NotificationChannelScopes.scopeId eq scopeId)
            }

            ScopeType.NODE -> {
                conditions += NotificationChannelScopes.scopeType eq NotificationChannelScopeType.ALL_NODES.name
                conditions += (NotificationChannelScopes.scopeType eq NotificationChannelScopeType.NODE.name) and
                    (NotificationChannelScopes.scopeId eq scopeId)
            }

            else -> return@transaction emptyList()
        }
        if (conditions.isEmpty()) return@transaction emptyList()
        val condition = conditions.reduce { a, b -> a or b }
        val channelIds = NotificationChannelScopes.selectAll()
            .where { condition }
            .map { it[NotificationChannelScopes.channelId].value }
            .distinct()
        if (channelIds.isEmpty()) return@transaction emptyList()
        loadChannels(
            NotificationChannels.selectAll()
                .where { (NotificationChannels.id inList channelIds) and (NotificationChannels.enabled eq true) }
                .orderBy(NotificationChannels.name)
                .toList()
        )
    }
}

class AlertThresholdChannelRepositoryImpl : AlertThresholdChannelRepository {

    override fun listChannelIds(thresholdId: Uuid): List<Uuid> = transaction {
        AlertThresholdChannels.selectAll()
            .where { AlertThresholdChannels.thresholdId eq thresholdId }
            .map { it[AlertThresholdChannels.channelId].value }
    }

    override fun listChannelIdsByThresholds(thresholdIds: List<Uuid>): Map<Uuid, List<Uuid>> = transaction {
        if (thresholdIds.isEmpty()) return@transaction emptyMap()
        AlertThresholdChannels.selectAll()
            .where { AlertThresholdChannels.thresholdId inList thresholdIds }
            .groupBy({ it[AlertThresholdChannels.thresholdId].value }, { it[AlertThresholdChannels.channelId].value })
    }

    override fun replaceForThreshold(thresholdId: Uuid, channelIds: List<Uuid>) {
        transaction {
            AlertThresholdChannels.deleteWhere { AlertThresholdChannels.thresholdId eq thresholdId }
            channelIds.distinct().forEach { channelId ->
                AlertThresholdChannels.insert {
                    it[AlertThresholdChannels.thresholdId] = EntityID(thresholdId, AlertThresholds)
                    it[AlertThresholdChannels.channelId] = EntityID(channelId, NotificationChannels)
                }
            }
        }
    }

    override fun deleteForThreshold(thresholdId: Uuid) {
        transaction {
            AlertThresholdChannels.deleteWhere { AlertThresholdChannels.thresholdId eq thresholdId }
        }
    }
}

private fun loadChannels(rows: List<ResultRow>): List<NotificationChannelRow> {
    if (rows.isEmpty()) return emptyList()
    val ids = rows.map { it[NotificationChannels.id].value }
    val scopes = NotificationChannelScopes.selectAll()
        .where { NotificationChannelScopes.channelId inList ids }
        .mapNotNull { row ->
            val type = NotificationChannelScopeType.parse(row[NotificationChannelScopes.scopeType]) ?: return@mapNotNull null
            row[NotificationChannelScopes.channelId].value to NotificationChannelScope(type, row[NotificationChannelScopes.scopeId])
        }
        .groupBy({ it.first }, { it.second })
    return rows.map { it.toChannelRow(scopes[it[NotificationChannels.id].value].orEmpty()) }
}

private fun loadChannel(id: Uuid): NotificationChannelRow? {
    val rows = NotificationChannels.selectAll()
        .where { NotificationChannels.id eq id }
        .toList()
    return loadChannels(rows).firstOrNull()
}

private fun replaceScopes(channelId: Uuid, scopes: List<NotificationChannelScope>) {
    NotificationChannelScopes.deleteWhere { NotificationChannelScopes.channelId eq channelId }
    scopes.distinctBy { it.type to it.id }.forEach { scope ->
        NotificationChannelScopes.insert {
            it[NotificationChannelScopes.channelId] = EntityID(channelId, NotificationChannels)
            it[NotificationChannelScopes.scopeType] = scope.type.name
            it[NotificationChannelScopes.scopeId] = scope.id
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

private fun ResultRow.toChannelRow(scopes: List<NotificationChannelScope>): NotificationChannelRow {
    val rawConfig = this[NotificationChannels.config]
    val config = if (rawConfig.isNullOrBlank()) {
        NotificationChannelConfig()
    } else {
        runCatching { channelJson.decodeFromString(NotificationChannelConfig.serializer(), rawConfig) }
            .getOrDefault(NotificationChannelConfig())
    }
    return NotificationChannelRow(
        id = this[NotificationChannels.id].value,
        type = NotificationChannelType.parse(this[NotificationChannels.type]) ?: NotificationChannelType.GENERIC,
        name = this[NotificationChannels.name],
        url = this[NotificationChannels.url],
        secretEncrypted = this[NotificationChannels.secretEncrypted],
        config = config,
        enabled = this[NotificationChannels.enabled],
        scopes = scopes,
        lastError = this[NotificationChannels.lastError],
        lastSuccessAt = this[NotificationChannels.lastSuccessAt]?.toUtcString()
    )
}
