package io.craftpanel.master.notifications

import io.craftpanel.master.notifications.providers.ChannelProviders
import io.craftpanel.master.notifications.providers.ChannelSupport
import kotlinx.serialization.json.Json

/** One provider-ready HTTP request. The sender adds retries/timeouts; formatters stay pure. */
data class HttpNotificationRequest(val url: String, val body: String, val contentType: String, val headers: Map<String, String>)

/**
 * Facade over the provider registry's request builders, kept for existing callers/tests. Provider
 * rules (validation, stored URLs/secrets, payloads) live in `notifications/providers/`.
 */
object ChannelPayloads {

    private val providers = ChannelProviders()

    fun build(channel: ResolvedChannel, notification: AlertNotification, json: Json): HttpNotificationRequest = providers.providerFor(channel.type).buildRequest(channel, notification, json)

    fun hmacSha256Hex(secret: String, body: String): String = ChannelSupport.hmacSha256Hex(secret, body)
}
