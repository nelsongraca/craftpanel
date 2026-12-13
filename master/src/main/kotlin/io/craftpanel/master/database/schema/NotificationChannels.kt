package io.craftpanel.master.database.schema

import org.jetbrains.exposed.v1.core.dao.id.UuidTable
import org.jetbrains.exposed.v1.datetime.CurrentDateTime
import org.jetbrains.exposed.v1.datetime.datetime

/**
 * A global outbound alert delivery target. Channels are attached directly to alert thresholds via
 * [AlertThresholdChannels]; [NotificationChannelScopes] limits which thresholds a channel may be
 * attached to and who may manage it. Credentials live in [secretEncrypted] (AES-GCM via the shared
 * SecretCipher); deployment secrets stay in config/env.
 */
object NotificationChannels : UuidTable("notification_channels") {

    val type = varchar("type", 32)
    val name = varchar("name", 100)
    val url = varchar("url", 1024)

    // Discord webhook token, Gotify app token, ntfy access token or generic HMAC key. Null = none.
    val secretEncrypted = text("secret_encrypted").nullable()

    // Provider-specific non-secret options (ntfy topic/priority). JSON stored as text.
    val config = text("config").nullable()

    val enabled = bool("enabled").default(true)

    val lastError = text("last_error").nullable()
    val lastSuccessAt = datetime("last_success_at").nullable()
    val createdAt = datetime("created_at").defaultExpression(CurrentDateTime)
    val updatedAt = datetime("updated_at").defaultExpression(CurrentDateTime)
}
