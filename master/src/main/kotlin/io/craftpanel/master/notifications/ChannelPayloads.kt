package io.craftpanel.master.notifications

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URLEncoder
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** One provider-ready HTTP request. The sender adds retries/timeouts; formatters stay pure. */
data class HttpNotificationRequest(val url: String, val body: String, val contentType: String, val headers: Map<String, String>)

/**
 * Builds provider-specific payloads. Kept side-effect free so every preset can be asserted without
 * a network call. [ResolvedChannel.url] is the effective target (for Discord/Slack the webhook URL
 * decrypted from the secret); [ResolvedChannel.secret] is only used for auth/signing.
 */
object ChannelPayloads {

    private const val MAX_TEXT = 3500

    fun build(channel: ResolvedChannel, notification: AlertNotification, json: Json): HttpNotificationRequest = when (channel.type) {
        NotificationChannelType.GENERIC -> generic(channel, notification, json)
        NotificationChannelType.DISCORD -> discord(channel, notification, json)
        NotificationChannelType.SLACK -> slack(channel, notification, json)
        NotificationChannelType.GOTIFY -> gotify(channel, notification, json)
        NotificationChannelType.NTFY -> ntfy(channel, notification)
    }

    private fun generic(channel: ResolvedChannel, notification: AlertNotification, json: Json): HttpNotificationRequest {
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
        val headers = if (channel.secret.isNullOrBlank()) emptyMap() else mapOf("X-CraftPanel-Signature" to "sha256=" + hmacSha256Hex(channel.secret, body))
        return HttpNotificationRequest(channel.url, body, "application/json", headers)
    }

    private fun discord(channel: ResolvedChannel, notification: AlertNotification, json: Json): HttpNotificationRequest {
        val colour = if (notification.resolved) 0x4ADE80 else 0xF87171
        val payload = DiscordPayload(
            username = "CraftPanel",
            embeds = listOf(
                DiscordEmbed(
                    title = (if (notification.resolved) "Resolved: " else "Alert: ") + notification.targetName,
                    description = truncate(notification.message),
                    color = colour,
                    timestamp = if (notification.resolved) notification.resolvedAt else notification.firedAt,
                    footer = DiscordFooter(notification.networkName ?: "CraftPanel")
                )
            )
        )
        return HttpNotificationRequest(channel.url, json.encodeToString(DiscordPayload.serializer(), payload), "application/json", emptyMap())
    }

    private fun slack(channel: ResolvedChannel, notification: AlertNotification, json: Json): HttpNotificationRequest {
        val text = buildString {
            append(if (notification.resolved) ":white_check_mark: *Resolved*" else ":rotating_light: *Alert*")
            append(" — ")
            append(notification.targetName)
            append('\n')
            append(notification.message)
        }
        val payload = SlackPayload(text = truncate(text))
        return HttpNotificationRequest(channel.url, json.encodeToString(SlackPayload.serializer(), payload), "application/json", emptyMap())
    }

    private fun gotify(channel: ResolvedChannel, notification: AlertNotification, json: Json): HttpNotificationRequest {
        val payload = GotifyPayload(
            title = (if (notification.resolved) "Resolved: " else "Alert: ") + notification.targetName,
            message = truncate(notification.message),
            priority = channel.config.priority ?: if (notification.resolved) 2 else 8
        )
        val headers = if (channel.secret.isNullOrBlank()) emptyMap() else mapOf("X-Gotify-Key" to channel.secret)
        return HttpNotificationRequest(channel.url.trimEnd('/') + "/message", json.encodeToString(GotifyPayload.serializer(), payload), "application/json", headers)
    }

    private fun ntfy(channel: ResolvedChannel, notification: AlertNotification): HttpNotificationRequest {
        val topic = channel.config.topic?.takeIf { it.isNotBlank() } ?: ""
        val priority = channel.config.priority ?: if (notification.resolved) 2 else 5
        val headers = buildMap {
            put("Title", encodeHeader(if (notification.resolved) "Resolved: ${notification.targetName}" else "Alert: ${notification.targetName}"))
            put("Priority", priority.coerceIn(1, 5).toString())
            put("Tags", if (notification.resolved) "white_check_mark" else "warning")
            if (!channel.secret.isNullOrBlank()) put("Authorization", "Bearer ${channel.secret}")
        }
        return HttpNotificationRequest(
            url = channel.url.trimEnd('/') + "/" + encodePath(topic),
            body = truncate(notification.message),
            contentType = "text/plain; charset=utf-8",
            headers = headers
        )
    }

    private fun encodeHeader(value: String): String = value.replace("\r", " ").replace("\n", " ")

    private fun encodePath(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun truncate(value: String): String = if (value.length <= MAX_TEXT) value else value.take(MAX_TEXT) + "…"

    fun hmacSha256Hex(secret: String, body: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        return mac.doFinal(body.toByteArray()).joinToString("") { "%02x".format(it) }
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

@Serializable
internal data class DiscordPayload(val username: String, val embeds: List<DiscordEmbed>)

@Serializable
internal data class DiscordEmbed(val title: String, val description: String, val color: Int, val timestamp: String?, val footer: DiscordFooter)

@Serializable
internal data class DiscordFooter(val text: String)

@Serializable
internal data class SlackPayload(val text: String)

@Serializable
internal data class GotifyPayload(val title: String, val message: String, val priority: Int)
