package io.craftpanel.master.database.schema

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.dao.id.UuidTable
import org.jetbrains.exposed.v1.datetime.CurrentDateTime
import org.jetbrains.exposed.v1.datetime.datetime

object Servers : UuidTable("servers") {

    /** Max length of the comma-separated `custom_hostname` list. */
    const val CUSTOM_HOSTNAME_MAX_LENGTH = 1000

    /** Max length of the agent-reported `status`; must fit `CRASH_LOOPED` (12). */
    const val STATUS_MAX_LENGTH = 20

    val name = varchar("name", 100).uniqueIndex()
    val displayName = varchar("display_name", 100).default("")
    val description = varchar("description", 500).nullable()
    val nodeId = reference("node_id", Nodes, onDelete = ReferenceOption.CASCADE)
    val networkId = reference("network_id", ServerNetworks, onDelete = ReferenceOption.SET_NULL)
        .nullable()
    val serverType = varchar("server_type", 20).default("VANILLA")
    val mcVersion = varchar("mc_version", 16).default("LATEST")
    val status = varchar("status", STATUS_MAX_LENGTH).default("STOPPED") // agent-reported; never STARTING/STOPPING (synthesizeStatus owns those)

    // Master's intent for this server: NULL=unset, "RUNNING", "STOPPED". Mirrors the desired-state
    // envelope; the agent converges to it and owns crash-restart. Read-time synthesis combines this
    // with the reported `status` to produce the status surfaced via the API.
    val desiredStatus = varchar("desired_status", 10).nullable()
    val hostPort = integer("host_port")
    val memoryMb = integer("memory_mb")
    val cpuLimitMillicores = integer("cpu_limit_millicores").default(0) // 0 = unlimited
    val exposedExternally = bool("exposed_externally").default(false)
    val publicSubdomain = varchar("public_subdomain", 253).nullable()
        .uniqueIndex()
    val dnsRecordId = varchar("dns_record_id", 100).nullable()
    val dnsRecordName = varchar("dns_record_name", 255).nullable()

    // Comma-separated list of mc-router routing names (mc-router accepts a comma-separated host
    // list). Widened from 253 so several hostnames fit; per-hostname uniqueness is enforced in
    // ServerHostnames validation, not by this column.
    val customHostname = varchar("custom_hostname", CUSTOM_HOSTNAME_MAX_LENGTH).nullable()
        .uniqueIndex()
    val configMode = varchar("config_mode", 10).default("MANAGED") // MANAGED | MANUAL
    val stopCommand = varchar("stop_command", 64).default("stop")
    val itzgImageTag = varchar("itzg_image_tag", 100).default("latest")

    // TYPE=CUSTOM support — only meaningful for CUSTOM servers.
    val customServerJar = varchar("custom_server_jar", 512).nullable()

    // Container-internal listen port. Null = derive from server_type (25565 game / 25577 proxy).
    val containerListenPort = integer("container_listen_port").nullable()

    // Container-internal listen protocol: TCP | UDP | BOTH (BOTH binds the same host port on both).
    val containerProtocol = varchar("container_protocol", 4).default("TCP")

    // NetherNet signalling routed through the node's managed Traefik (HTTP Host routing on the
    // shared hostnames). The port is container-internal TCP and is never published on the host.
    val bedrockEnabled = bool("bedrock_enabled").default(false)
    val bedrockSignallingPort = integer("bedrock_signalling_port").nullable()

    // Passed through to itzg as DISABLE_HEALTHCHECK=true / FORCE_REDOWNLOAD=true.
    val disableHealthcheck = bool("disable_healthcheck").default(false)
    val forceRedownload = bool("force_redownload").default(false)

    // Whether the agent attaches to this server's JVM and emits heap/non-heap metrics.
    // Default enabled; disabling stops the extra `docker exec` per poll for this server.
    val jvmMetricsEnabled = bool("jvm_metrics_enabled").default(true)

    // Admin override (server.dir_override) for the `servers/<name>` data directory segment.
    // NULL = derive from the server id. Unique per node is enforced in the service, not here.
    val dataDirName = varchar("data_dir_name", 100).nullable()

    // UI-only marker: a config change was saved that the running container has not applied yet.
    // Set only by ServerSpecSync (paired with the spec re-push) and cleared when the agent reports a
    // genuine STARTING transition that applied the pending spec.
    val restartPending = bool("restart_pending").default(false)

    // Whether the agent is known to hold this server's current runtime spec. False only while a
    // spec-change push is known to have failed (agent offline); a later successful push — reconnect
    // pushAll, or a panel restart — restores it. Gates clearing restartPending: a STARTING report
    // only proves the spec was applied when it was actually delivered.
    val specDelivered = bool("spec_delivered").default(true)
    val disabled = bool("disabled").default(false)
    val expiresAt = datetime("expires_at").nullable()
    val proxyMotd = varchar("proxy_motd", 500).nullable()
    val proxyMaxPlayers = integer("proxy_max_players").nullable()
    val proxyForwardingMode = varchar("proxy_forwarding_mode", 20).nullable()

    // Proxy listens for the HAProxy PROXY protocol (Velocity haproxy-protocol / Bungee listeners[0].proxy_protocol).
    val proxyProtocol = bool("proxy_protocol").default(false)
    val forwardingSecretEnc = text("forwarding_secret_enc").nullable()

    // Backend-side forwarding patch file (container path, e.g. /data/craftpanel-paper-global.yml)
    // injected as PATCH_DEFINITIONS for this server. Master-owned — never a user-editable env var.
    val forwardingPatchFile = varchar("forwarding_patch_file", 255).nullable()
    val backupSchedule = varchar("backup_schedule", 64).nullable()
    val backupMaxCount = integer("backup_max_count").default(10)
    val backupScheduleLastFired = datetime("backup_schedule_last_fired").nullable()
    val lastPlayerCount = integer("last_player_count").nullable()
    val lastPlayerNames = varchar("last_player_names", 1000).nullable()
    val lastPlayerUpdate = datetime("last_player_update").nullable()

    // Apparent size of the data directory (`du -sb` semantics), sampled slowly by the agent.
    // Latest-value only — nullable until the first sample lands.
    val diskUsedBytes = long("disk_used_bytes").nullable()
    val diskUsedAt = datetime("disk_used_at").nullable()
    val lastSeenAt = datetime("last_seen_at").nullable()
    val createdAt = datetime("created_at").defaultExpression(CurrentDateTime)
    val updatedAt = datetime("updated_at").defaultExpression(CurrentDateTime)
}
