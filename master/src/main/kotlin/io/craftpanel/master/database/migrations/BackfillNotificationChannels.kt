package io.craftpanel.master.database.migrations

import io.craftpanel.master.database.SchemaMigrator
import io.craftpanel.master.database.schema.AlertThresholdChannels
import io.craftpanel.master.database.schema.NotificationChannelScopes
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.slf4j.LoggerFactory

/**
 * True when `notification_channels` still carries the pre-redesign network-owned columns. The
 * backfill must read them before `SchemaMigrator` drops them.
 */
fun JdbcTransaction.hasLegacyNotificationChannelColumns(): Boolean {
    val tableExists = exec(
        "SELECT 1 FROM information_schema.tables WHERE table_name = 'notification_channels'"
    ) { rs -> rs.next() } ?: false
    if (!tableExists) return false
    return exec(
        "SELECT 1 FROM information_schema.columns WHERE table_name = 'notification_channels' AND column_name = 'network_id'"
    ) { rs -> rs.next() } ?: false
}

/**
 * One-time migration from network-owned notification channels to global channels with multi-scope
 * ownership and direct threshold links.
 *
 * The new tables are created by the main schema migration while the old `network_id` and
 * `include_node_alerts` columns still exist. This copies each legacy channel to a `NETWORK` scope
 * (plus `NODE` scopes when it opted into node alerts) and links it to every existing threshold it
 * covered. `SchemaMigrator` then drops the legacy columns.
 */
fun JdbcTransaction.backfillNotificationChannels() {
    val log = LoggerFactory.getLogger("NotificationChannelMigration")

    if (!hasLegacyNotificationChannelColumns()) return

    data class LegacyChannel(val id: String, val networkId: String, val includeNodeAlerts: Boolean)

    val legacy = mutableListOf<LegacyChannel>()
    exec("SELECT id, network_id, include_node_alerts FROM notification_channels") { rs ->
        while (rs.next()) {
            legacy += LegacyChannel(rs.getString(1), rs.getString(2), rs.getBoolean(3))
        }
    }

    for (channel in legacy) {
        exec(
            """
            INSERT INTO notification_channel_scopes (id, channel_id, scope_type, scope_id)
            SELECT gen_random_uuid(), '${channel.id}', 'NETWORK', '${channel.networkId}'
            WHERE NOT EXISTS (
                SELECT 1 FROM notification_channel_scopes
                WHERE channel_id = '${channel.id}' AND scope_type = 'NETWORK' AND scope_id = '${channel.networkId}'
            )
            """.trimIndent()
        )

        exec(
            """
            INSERT INTO alert_threshold_channels (threshold_id, channel_id)
            SELECT t.id, '${channel.id}'
            FROM alert_thresholds t
            JOIN servers s ON t.scope_id = s.id
            WHERE t.scope_type = 'SERVER' AND s.network_id = '${channel.networkId}'
            ON CONFLICT DO NOTHING
            """.trimIndent()
        )

        if (channel.includeNodeAlerts) {
            exec(
                """
                INSERT INTO notification_channel_scopes (id, channel_id, scope_type, scope_id)
                SELECT gen_random_uuid(), '${channel.id}', 'NODE', n.node_id
                FROM (SELECT DISTINCT node_id FROM servers WHERE network_id = '${channel.networkId}') n
                WHERE NOT EXISTS (
                    SELECT 1 FROM notification_channel_scopes
                    WHERE channel_id = '${channel.id}' AND scope_type = 'NODE' AND scope_id = n.node_id
                )
                """.trimIndent()
            )
            exec(
                """
                INSERT INTO alert_threshold_channels (threshold_id, channel_id)
                SELECT t.id, '${channel.id}'
                FROM alert_thresholds t
                WHERE t.scope_type = 'NODE'
                  AND t.scope_id IN (SELECT DISTINCT node_id FROM servers WHERE network_id = '${channel.networkId}')
                ON CONFLICT DO NOTHING
                """.trimIndent()
            )
        }
    }

    if (legacy.isNotEmpty()) {
        log.info("Migrated {} network notification channel(s) to scoped channels", legacy.size)
    }
}
