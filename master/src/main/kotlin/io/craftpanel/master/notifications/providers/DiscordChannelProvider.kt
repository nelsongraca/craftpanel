package io.craftpanel.master.notifications.providers

import io.craftpanel.master.notifications.AlertNotification
import io.craftpanel.master.notifications.HttpNotificationRequest
import io.craftpanel.master.notifications.NotificationChannelType
import io.craftpanel.master.notifications.ResolvedChannel
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

class DiscordChannelProvider : WebhookChannelProvider() {

    override val type = NotificationChannelType.DISCORD

    override fun buildRequest(channel: ResolvedChannel, notification: AlertNotification, json: Json): HttpNotificationRequest {
        val colour = if (notification.resolved) 0x4ADE80 else 0xF87171
        val payload = DiscordPayload(
            username = "CraftPanel",
            embeds = listOf(
                DiscordEmbed(
                    title = (if (notification.resolved) "Resolved: " else "Alert: ") + notification.targetName,
                    description = ChannelSupport.truncate(notification.message),
                    color = colour,
                    timestamp = if (notification.resolved) notification.resolvedAt else notification.firedAt,
                    footer = DiscordFooter(notification.networkName ?: "CraftPanel")
                )
            )
        )
        return HttpNotificationRequest(channel.url, json.encodeToString(DiscordPayload.serializer(), payload), "application/json", emptyMap())
    }
}

@Serializable
internal data class DiscordPayload(val username: String, val embeds: List<DiscordEmbed>)

@Serializable
internal data class DiscordEmbed(val title: String, val description: String, val color: Int, val timestamp: String?, val footer: DiscordFooter)

@Serializable
internal data class DiscordFooter(val text: String)
