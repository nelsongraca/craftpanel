package io.craftpanel.master.database

import io.craftpanel.master.database.migrations.hasLegacyNotificationChannelColumns
import io.craftpanel.master.database.schema.AlertThresholdChannels
import io.craftpanel.master.database.schema.AlertThresholds
import io.craftpanel.master.database.schema.Nodes
import io.craftpanel.master.database.schema.NotificationChannelScopes
import io.craftpanel.master.database.schema.ServerNetworks
import io.craftpanel.master.database.schema.Servers
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.TestAbortedException
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import kotlin.uuid.Uuid

/**
 * Regression coverage for the notification-channel schema upgrade.
 *
 * This cannot run on the shared in-memory H2 database: the migration reads PostgreSQL's
 * `information_schema` and uses PostgreSQL DDL. The previous bug was only visible on an existing
 * database — creating the new tables in a nested migration made the main migration emit their
 * indexes a second time and master refused to start.
 */
class NotificationChannelMigrationTest :
    FunSpec({

        lateinit var postgres: GenericContainer<Nothing>
        var started = false

        fun connect(applicationName: String) {
            // A distinct application name makes Exposed build a fresh Database instance, whose
            // metadata is re-read — exactly what a real restart (new JVM) does. Reusing the first
            // instance would compare the migration against its stale pre-migration metadata.
            Database.connect(
                url = "jdbc:postgresql://${postgres.host}:${postgres.getMappedPort(5432)}/craftpanel?ApplicationName=$applicationName",
                driver = "org.postgresql.Driver",
                user = "craftpanel",
                password = "craftpanel"
            )
        }

        beforeSpec {
            postgres = try {
                GenericContainer<Nothing>("postgres:16-alpine").apply {
                    withEnv("POSTGRES_DB", "craftpanel")
                    withEnv("POSTGRES_USER", "craftpanel")
                    withEnv("POSTGRES_PASSWORD", "craftpanel")
                    withExposedPorts(5432)
                    waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2))
                    start()
                }.also { started = true }
            } catch (e: Exception) {
                throw TestAbortedException("Docker is required for the notification channel migration test: ${e.message}")
            }

            connect(applicationName = "migration-fresh")
        }

        afterSpec {
            // Point Exposed back at the shared in-memory database so unrelated specs keep working.
            Database.connect("jdbc:h2:mem:craftpanel_test;DB_CLOSE_DELAY=-1", driver = "org.h2.Driver")
            if (started) postgres.stop()
        }

        test("upgrades a legacy network channel and stays idempotent on restart") {
            // Current schema, then seed representative data.
            DatabaseFactory.migrateSchema()

            val networkId = transaction {
                ServerNetworks.insert { it[ServerNetworks.name] = "legacy-net" }[ServerNetworks.id].value
            }
            val nodeId = transaction {
                Nodes.insert {
                    it[Nodes.displayName] = "legacy-node"
                    it[Nodes.hostname] = "legacy-node"
                    it[Nodes.publicIp] = "1.2.3.4"
                    it[Nodes.privateIp] = "10.0.0.1"
                    it[Nodes.tokenHash] = "a".repeat(64)
                }[Nodes.id].value
            }
            val serverId = transaction {
                Servers.insert {
                    it[Servers.name] = "legacy-server"
                    it[Servers.displayName] = "Legacy Server"
                    it[Servers.nodeId] = EntityID(nodeId, Nodes)
                    it[Servers.networkId] = networkId
                    it[Servers.hostPort] = 25565
                    it[Servers.memoryMb] = 1024
                }[Servers.id].value
            }
            val thresholdId = transaction {
                AlertThresholds.insert {
                    it[AlertThresholds.scopeType] = "SERVER"
                    it[AlertThresholds.scopeId] = serverId
                    it[AlertThresholds.metric] = "cpu_percent"
                    it[AlertThresholds.thresholdValue] = 90.0
                }[AlertThresholds.id].value
            }
            val channelId = Uuid.random()

            // Downgrade the notification tables to the previous release's shape: network-owned
            // channels with an opt-in node flag.
            transaction {
                exec("DROP TABLE alert_threshold_channels")
                exec("DROP TABLE notification_channel_scopes")
                exec("ALTER TABLE notification_channels ADD COLUMN network_id uuid")
                exec("ALTER TABLE notification_channels ADD COLUMN include_node_alerts boolean NOT NULL DEFAULT false")
                exec("CREATE UNIQUE INDEX notification_channels_network_id_name_unique ON notification_channels(network_id, name)")
                exec(
                    """
                    INSERT INTO notification_channels (id, network_id, type, name, url, enabled, include_node_alerts)
                    VALUES ('$channelId', '$networkId', 'GENERIC', 'legacy-ops', 'https://example.test/hook', true, true)
                    """.trimIndent()
                )
            }

            // Before the fix this threw "relation notification_channel_scopes_channel_id already exists".
            connect(applicationName = "migration-upgrade")
            DatabaseFactory.migrateSchema()

            val scopes = transaction {
                NotificationChannelScopes.selectAll()
                    .map { it[NotificationChannelScopes.scopeType] to it[NotificationChannelScopes.scopeId] }
            }
            scopes shouldContainExactlyInAnyOrder listOf("NETWORK" to networkId, "NODE" to nodeId)

            val linkedThresholds = transaction {
                AlertThresholdChannels.selectAll()
                    .map { it[AlertThresholdChannels.thresholdId].value }
            }
            linkedThresholds shouldBe listOf(thresholdId)

            transaction {
                hasLegacyNotificationChannelColumns() shouldBe false
            }

            // A normal restart after the upgrade must not re-emit any indexes either.
            connect(applicationName = "migration-restart")
            DatabaseFactory.migrateSchema()
        }
    })
