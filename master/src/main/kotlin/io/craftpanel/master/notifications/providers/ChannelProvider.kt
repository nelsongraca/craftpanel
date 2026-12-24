package io.craftpanel.master.notifications.providers

import io.craftpanel.master.notifications.AlertNotification
import io.craftpanel.master.notifications.HttpNotificationRequest
import io.craftpanel.master.notifications.NotificationChannelConfig
import io.craftpanel.master.notifications.NotificationChannelRow
import io.craftpanel.master.notifications.NotificationChannelType
import io.craftpanel.master.notifications.ResolvedChannel
import kotlinx.serialization.json.Json

/** Raw provider-facing input from a create (existing == null) or update request. */
data class ChannelInput(val url: String? = null, val secret: String? = null, val clearSecret: Boolean = false, val config: NotificationChannelConfig? = null)

/** What the service should store in `secret_encrypted` after [ChannelProvider.prepare]. */
sealed interface SecretDirective {
    /** Keep the existing ciphertext unchanged (update with no secret change). */
    data object KeepExisting : SecretDirective

    /** Store no secret. */
    data object Clear : SecretDirective

    /** Encrypt and store [plaintext]. */
    data class Set(val plaintext: String) : SecretDirective
}

/** Result of provider-specific create/update validation and normalization. */
data class PreparedChannel(val url: String, val config: NotificationChannelConfig, val secret: SecretDirective)

/** Whether a stored channel is ready to build a request, or why it is not. */
sealed interface ResolvedChannelResult {
    data class Ready(val channel: ResolvedChannel) : ResolvedChannelResult

    data class Unusable(val message: String) : ResolvedChannelResult
}

/**
 * One notification-channel type's complete rule set: validation/normalization on create and
 * update (including how its URL and secret are stored), resolving the effective target URL at
 * delivery time, and building the provider-specific HTTP request. Shared encryption, HTTP
 * retries and delivery bookkeeping stay in the service and sender.
 */
interface ChannelProvider {

    val type: NotificationChannelType

    fun prepare(existing: NotificationChannelRow?, input: ChannelInput): PreparedChannel

    fun resolve(channel: NotificationChannelRow, decryptedSecret: String?): ResolvedChannelResult

    fun buildRequest(channel: ResolvedChannel, notification: AlertNotification, json: Json): HttpNotificationRequest
}
