package io.craftpanel.master.notifications.providers

import io.craftpanel.master.notifications.AlertNotification
import io.craftpanel.master.notifications.HttpNotificationRequest
import io.craftpanel.master.notifications.NotificationChannelConfig
import io.craftpanel.master.notifications.NotificationChannelRow
import io.craftpanel.master.notifications.NotificationChannelType
import io.craftpanel.master.notifications.ResolvedChannel
import io.craftpanel.master.service.UnprocessableException
import kotlinx.serialization.json.Json

class NtfyChannelProvider : ChannelProvider {

    override val type = NotificationChannelType.NTFY

    override fun prepare(existing: NotificationChannelRow?, input: ChannelInput): PreparedChannel {
        val url = when {
            existing == null -> ChannelSupport.validateUrl(input.url?.takeIf { it.isNotBlank() } ?: "https://ntfy.sh")
            input.url != null -> ChannelSupport.validateUrl(input.url)
            else -> existing.url
        }
        val config = normalizeConfig(input.config ?: existing?.config ?: NotificationChannelConfig())
        val secret = when {
            !input.secret.isNullOrBlank() -> SecretDirective.Set(input.secret)
            existing == null -> SecretDirective.Clear
            input.clearSecret -> SecretDirective.Clear
            else -> SecretDirective.KeepExisting
        }
        return PreparedChannel(url, config, secret)
    }

    override fun resolve(channel: NotificationChannelRow, decryptedSecret: String?): ResolvedChannelResult {
        if (channel.config.topic.isNullOrBlank()) return ResolvedChannelResult.Unusable("ntfy topic is not configured")
        if (channel.url.isBlank()) return ResolvedChannelResult.Unusable("Channel URL is not configured")
        return ResolvedChannelResult.Ready(
            ResolvedChannel(channel.id, channel.type, channel.name, channel.url, decryptedSecret, channel.config)
        )
    }

    override fun buildRequest(channel: ResolvedChannel, notification: AlertNotification, json: Json): HttpNotificationRequest {
        val topic = channel.config.topic?.takeIf { it.isNotBlank() } ?: ""
        val priority = channel.config.priority ?: if (notification.resolved) 2 else 5
        val headers = buildMap {
            put("Title", ChannelSupport.encodeHeader(if (notification.resolved) "Resolved: ${notification.targetName}" else "Alert: ${notification.targetName}"))
            put("Priority", priority.coerceIn(1, 5).toString())
            put("Tags", if (notification.resolved) "white_check_mark" else "warning")
            if (!channel.secret.isNullOrBlank()) put("Authorization", "Bearer ${channel.secret}")
        }
        return HttpNotificationRequest(
            url = channel.url.trimEnd('/') + "/" + ChannelSupport.encodePath(topic),
            body = ChannelSupport.truncate(notification.message),
            contentType = "text/plain; charset=utf-8",
            headers = headers
        )
    }

    private fun normalizeConfig(config: NotificationChannelConfig): NotificationChannelConfig = config.copy(
        topic = ChannelSupport.normalizeTopic(config.topic ?: throw UnprocessableException("ntfy topic is required"))
    )
}
