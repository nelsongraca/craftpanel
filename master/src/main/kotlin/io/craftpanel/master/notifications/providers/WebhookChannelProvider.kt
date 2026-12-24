package io.craftpanel.master.notifications.providers

import io.craftpanel.master.notifications.NotificationChannelConfig
import io.craftpanel.master.notifications.NotificationChannelRow
import io.craftpanel.master.notifications.ResolvedChannel
import io.craftpanel.master.service.UnprocessableException

/**
 * Shared rules for Discord and Slack: the secret is the full webhook URL, the stored clear URL is
 * only its origin, and updates keep the stored URL unless a new secret replaces it.
 */
abstract class WebhookChannelProvider : ChannelProvider {

    override fun prepare(existing: NotificationChannelRow?, input: ChannelInput): PreparedChannel {
        if (existing == null) {
            val fullUrl = ChannelSupport.requireSecret(input.secret, "Webhook URL")
            return PreparedChannel(
                url = ChannelSupport.webhookOrigin(fullUrl),
                config = input.config ?: NotificationChannelConfig(),
                secret = SecretDirective.Set(fullUrl)
            )
        }
        if (!input.secret.isNullOrBlank()) {
            val fullUrl = input.secret.trim()
            return PreparedChannel(
                url = ChannelSupport.webhookOrigin(fullUrl),
                config = input.config ?: existing.config,
                secret = SecretDirective.Set(fullUrl)
            )
        }
        val secret = when {
            input.clearSecret -> SecretDirective.Clear
            existing.secretEncrypted != null -> SecretDirective.KeepExisting
            else -> throw UnprocessableException("Webhook URL is required")
        }
        if (secret == SecretDirective.Clear) throw UnprocessableException("Webhook URL is required")
        return PreparedChannel(existing.url, input.config ?: existing.config, secret)
    }

    override fun resolve(channel: NotificationChannelRow, decryptedSecret: String?): ResolvedChannelResult {
        // Legacy rows may still carry a full URL in `url`; prefer the decrypted secret when present.
        val effectiveUrl = decryptedSecret?.takeIf { it.isNotBlank() } ?: channel.url
        if (effectiveUrl.isBlank()) return ResolvedChannelResult.Unusable("Channel URL is not configured")
        return ResolvedChannelResult.Ready(
            ResolvedChannel(channel.id, channel.type, channel.name, effectiveUrl, decryptedSecret, channel.config)
        )
    }
}
