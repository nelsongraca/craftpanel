package io.craftpanel.master.notifications.providers

import io.craftpanel.master.notifications.AlertNotification
import io.craftpanel.master.notifications.HttpNotificationRequest
import io.craftpanel.master.notifications.NotificationChannelType
import io.craftpanel.master.notifications.ResolvedChannel
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

class SlackChannelProvider : WebhookChannelProvider() {

    override val type = NotificationChannelType.SLACK

    override fun buildRequest(channel: ResolvedChannel, notification: AlertNotification, json: Json): HttpNotificationRequest {
        val text = buildString {
            append(if (notification.resolved) ":white_check_mark: *Resolved*" else ":rotating_light: *Alert*")
            append(" — ")
            append(notification.targetName)
            append('\n')
            append(notification.message)
        }
        val payload = SlackPayload(text = ChannelSupport.truncate(text))
        return HttpNotificationRequest(channel.url, json.encodeToString(SlackPayload.serializer(), payload), "application/json", emptyMap())
    }
}

@Serializable
internal data class SlackPayload(val text: String)
