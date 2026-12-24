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

class GotifyChannelProvider : ChannelProvider {

    override val type = NotificationChannelType.GOTIFY

    override fun prepare(existing: NotificationChannelRow?, input: ChannelInput): PreparedChannel {
        val url = if (existing == null) {
            ChannelSupport.validateUrl(input.url ?: throw UnprocessableException("Gotify server URL is required"))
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
        val payload = GotifyPayload(
            title = (if (notification.resolved) "Resolved: " else "Alert: ") + notification.targetName,
            message = ChannelSupport.truncate(notification.message),
            priority = channel.config.priority ?: if (notification.resolved) 2 else 8
        )
        val headers = if (channel.secret.isNullOrBlank()) emptyMap() else mapOf("X-Gotify-Key" to channel.secret)
        return HttpNotificationRequest(
            channel.url.trimEnd('/') + "/message",
            json.encodeToString(GotifyPayload.serializer(), payload),
            "application/json",
            headers
        )
    }
}

@Serializable
internal data class GotifyPayload(val title: String, val message: String, val priority: Int)
