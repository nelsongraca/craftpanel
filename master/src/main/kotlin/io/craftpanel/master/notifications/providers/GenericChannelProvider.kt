package io.craftpanel.master.notifications.providers

import io.craftpanel.master.notifications.AlertNotification
import io.craftpanel.master.notifications.HttpNotificationRequest
import io.craftpanel.master.notifications.NotificationChannelConfig
import io.craftpanel.master.notifications.NotificationChannelRow
import io.craftpanel.master.notifications.NotificationChannelType
import io.craftpanel.master.notifications.ResolvedChannel
import io.craftpanel.master.service.UnprocessableException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

class GenericChannelProvider : ChannelProvider {

    override val type = NotificationChannelType.GENERIC

    override fun prepare(existing: NotificationChannelRow?, input: ChannelInput): PreparedChannel {
        val url = if (existing == null) {
            ChannelSupport.validateUrl(input.url ?: throw UnprocessableException("Webhook URL is required"))
        } else {
            input.url?.let(ChannelSupport::validateUrl) ?: existing.url
        }
        val secret = when {
            !input.secret.isNullOrBlank() -> SecretDirective.Set(input.secret)
            existing == null -> SecretDirective.Clear
            input.clearSecret -> SecretDirective.Clear
            else -> SecretDirective.KeepExisting
        }
        return PreparedChannel(url, input.config ?: existing?.config ?: NotificationChannelConfig(), secret)
    }

    override fun resolve(channel: NotificationChannelRow, decryptedSecret: String?): ResolvedChannelResult {
        if (channel.url.isBlank()) return ResolvedChannelResult.Unusable("Channel URL is not configured")
        return ResolvedChannelResult.Ready(
            ResolvedChannel(channel.id, channel.type, channel.name, channel.url, decryptedSecret, channel.config)
        )
    }

    override fun buildRequest(channel: ResolvedChannel, notification: AlertNotification, json: Json): HttpNotificationRequest {
        val payload = GenericPayload(
            event = if (notification.resolved) "alert.resolved" else "alert.fired",
            alert = GenericAlert(
                eventId = notification.eventId,
                thresholdId = notification.thresholdId,
                scopeType = notification.scope.name,
                scopeId = notification.scopeId.toString(),
                scopeLabel = notification.targetName,
                metric = notification.metric,
                message = notification.message,
                firedAt = notification.firedAt,
                resolvedAt = notification.resolvedAt,
                urlPath = notification.urlPath
            ),
            network = notification.networkId?.let { GenericNetwork(it.toString(), notification.networkName) },
            timestamp = if (notification.resolved) notification.resolvedAt else notification.firedAt
        )
        val body = json.encodeToString(GenericPayload.serializer(), payload)
        val headers = if (channel.secret.isNullOrBlank()) {
            emptyMap()
        } else {
            mapOf("X-CraftPanel-Signature" to "sha256=" + ChannelSupport.hmacSha256Hex(channel.secret, body))
        }
        return HttpNotificationRequest(channel.url, body, "application/json", headers)
    }
}

@Serializable
internal data class GenericPayload(val version: Int = 1, val event: String, val alert: GenericAlert, val network: GenericNetwork? = null, val timestamp: String?)

@Serializable
internal data class GenericAlert(
    val eventId: String,
    val thresholdId: String,
    val scopeType: String,
    val scopeId: String,
    val scopeLabel: String,
    val metric: String,
    val message: String,
    val firedAt: String,
    val resolvedAt: String?,
    val urlPath: String
)

@Serializable
internal data class GenericNetwork(val id: String, val name: String?)
