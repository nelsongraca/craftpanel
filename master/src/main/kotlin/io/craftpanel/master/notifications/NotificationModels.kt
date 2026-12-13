package io.craftpanel.master.notifications

import io.craftpanel.master.auth.ScopeType
import io.craftpanel.master.domain.AgentEvent
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

/** Provider type of an outbound notification channel. */
enum class NotificationChannelType {
    GENERIC,
    DISCORD,
    SLACK,
    GOTIFY,
    NTFY;

    companion object {

        fun parse(raw: String): NotificationChannelType? = entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
    }
}

/** Where a channel may be attached and who may manage it. */
enum class NotificationChannelScopeType {
    ALL_SERVERS,
    NETWORK,
    SERVER,
    ALL_NODES,
    NODE;

    companion object {

        fun parse(raw: String): NotificationChannelScopeType? = entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
    }
}

data class NotificationChannelScope(val type: NotificationChannelScopeType, val id: Uuid?)

/**
 * Non-secret provider options. Stored as JSON in `notification_channels.config`; secrets live in
 * the encrypted column and never appear here.
 */
@Serializable
data class NotificationChannelConfig(val topic: String? = null, val priority: Int? = null)

data class PushSubscriptionRow(
    val id: Uuid,
    val userId: Uuid,
    val endpoint: String,
    val p256dh: String,
    val auth: String,
    val userAgent: String?,
    val failureCount: Int,
    val createdAt: String,
    val lastSeenAt: String
)

/** A channel after its secret has been decrypted and the effective target URL resolved. */
data class ResolvedChannel(val id: Uuid, val type: NotificationChannelType, val name: String, val url: String, val secret: String?, val config: NotificationChannelConfig)

data class NotificationChannelRow(
    val id: Uuid,
    val type: NotificationChannelType,
    val name: String,
    val url: String,
    val secretEncrypted: String?,
    val config: NotificationChannelConfig,
    val enabled: Boolean,
    val scopes: List<NotificationChannelScope>,
    val lastError: String?,
    val lastSuccessAt: String?
)

/**
 * An alert ready for outbound delivery: the persisted event plus the routing context resolved at
 * dispatch time (server/node name, owning network, click-through path).
 */
data class AlertNotification(
    val eventId: String,
    val thresholdId: String,
    val scope: ScopeType,
    val scopeId: Uuid,
    val scopeLabel: String,
    val targetName: String,
    val networkId: Uuid?,
    val networkName: String?,
    val metric: String,
    val message: String,
    val firedAt: String,
    val resolvedAt: String?,
    val urlPath: String
) {

    val resolved: Boolean get() = resolvedAt != null

    companion object {

        fun from(event: AgentEvent.AlertFiredEvent, targetName: String, networkId: Uuid?, networkName: String?, urlPath: String): AlertNotification {
            val scope = runCatching { ScopeType.valueOf(event.scopeType) }.getOrDefault(ScopeType.GLOBAL)
            return AlertNotification(
                eventId = event.eventId,
                thresholdId = event.thresholdId,
                scope = scope,
                scopeId = Uuid.parse(event.scopeId),
                scopeLabel = event.scopeType,
                targetName = targetName,
                networkId = networkId,
                networkName = networkName,
                metric = event.metric,
                message = event.message,
                firedAt = event.firedAt,
                resolvedAt = event.resolvedAt,
                urlPath = urlPath
            )
        }
    }
}

/** Outcome of one delivery attempt. [gone] means the subscription/channel no longer exists. */
sealed interface DeliveryOutcome {

    data object Success : DeliveryOutcome

    data class Failure(val message: String, val retryable: Boolean = true, val gone: Boolean = false, val retryAfterMs: Long? = null) : DeliveryOutcome
}
