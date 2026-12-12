package io.craftpanel.master.database.schema

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.dao.id.UuidTable
import org.jetbrains.exposed.v1.datetime.CurrentDateTime
import org.jetbrains.exposed.v1.datetime.datetime

/**
 * An outbound alert delivery target owned by one network. Server-scoped alerts fan out to the
 * server's network channels; node-scoped alerts only reach channels that opt in via
 * [includeNodeAlerts]. Credentials live in [secretEncrypted] (AES-GCM via the shared SecretCipher);
 * deployment secrets stay in config/env.
 */
object NotificationChannels : UuidTable("notification_channels") {

    val networkId = reference("network_id", ServerNetworks, onDelete = ReferenceOption.CASCADE)
    val type = varchar("type", 32)
    val name = varchar("name", 100)
    val url = varchar("url", 1024)

    // Discord webhook token, Gotify app token, ntfy access token or generic HMAC key. Null = none.
    val secretEncrypted = text("secret_encrypted").nullable()

    // Provider-specific non-secret options (ntfy topic/priority). JSON stored as text.
    val config = text("config").nullable()

    val enabled = bool("enabled").default(true)
    val includeNodeAlerts = bool("include_node_alerts").default(false)

    val lastError = text("last_error").nullable()
    val lastSuccessAt = datetime("last_success_at").nullable()
    val createdAt = datetime("created_at").defaultExpression(CurrentDateTime)
    val updatedAt = datetime("updated_at").defaultExpression(CurrentDateTime)

    init {
        uniqueIndex(networkId, name)
    }
}
