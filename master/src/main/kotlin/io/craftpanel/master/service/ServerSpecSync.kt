package io.craftpanel.master.service

import io.craftpanel.common.ContainerNames
import io.craftpanel.master.config.ImagesConfig
import io.craftpanel.master.database.entity.Server
import io.craftpanel.master.domain.DesiredStatus
import io.craftpanel.master.domain.ServerStatus
import io.craftpanel.master.domain.ServerType
import io.craftpanel.master.service.repo.EnvVarsRepository
import io.craftpanel.master.service.repo.ServerExtraPortRepository
import io.craftpanel.master.service.repo.ServerRepository
import io.craftpanel.master.service.repo.ServerView
import io.craftpanel.proto.MasterMessage
import io.craftpanel.proto.ServerDesiredState
import io.craftpanel.proto.StartContainerCommand
import io.craftpanel.proto.extraPortBinding
import io.craftpanel.proto.jvmMetricsPolicy
import io.craftpanel.proto.masterMessage
import io.craftpanel.proto.restartBudget
import io.craftpanel.proto.serverDesiredState
import io.craftpanel.proto.startContainerCommand
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

/**
 * Single owner of a server's runtime spec, its delivery to the agent, and the per-server
 * "restart pending" marker.
 *
 * [sendDesiredState] builds the envelope, sends it, and records `spec_delivered` in the same call —
 * every envelope carries the current spec, so a successful send means the agent holds it. Callers
 * never acknowledge separately.
 *
 * Every spec-feeding mutation runs inside [reconcile]: the runtime spec is built before and after
 * the mutation and, when it changed while the server is RUNNING, the agent's stored spec is
 * refreshed (so the next start / crash-recreate applies it) and the server is marked pending. A
 * changed spec on a stopped server needs no push — the next start envelope carries the current spec.
 *
 * [restartRequired] is the marker-only sibling for changes that need a restart but do not alter the
 * container spec (e.g. proxy config files written into the data dir).
 */
class ServerSpecSync(
    private val gateway: AgentGateway,
    private val modService: ModService,
    private val serverRepository: ServerRepository,
    private val envVarsRepository: EnvVarsRepository,
    private val extraPortRepository: ServerExtraPortRepository,
    /** Source of the server's mc-router routing label(s) — the single source of truth for the
     *  `mc-router.host` spec field, so no start path can drop it. */
    private val serverHostnames: ServerHostnames,
    /** Resolved per use so a live image-settings change takes effect without a restart. */
    private val imagesProvider: () -> ImagesConfig = { ImagesConfig("itzg/minecraft-server", "itzg/mc-proxy") },
    private val containerNamePrefix: String = ContainerNames.DEFAULT_PREFIX,
    private val restartBudgetProvider: () -> Pair<Int, Long> = { 5 to 600L },
    /** Global JVM-metrics poll interval (seconds), resolved per use so a settings change is live. */
    private val jvmMetricsPollIntervalProvider: () -> Int = { 30 }
) {

    private val names = ContainerNames(containerNamePrefix)
    private val images: ImagesConfig get() = imagesProvider()

    /**
     * Sends a `ServerDesiredState` envelope carrying master's intent, the full runtime spec, and the
     * current restart budget. The agent stores it and converges (owning crash-restart within budget).
     * Records `spec_delivered = ok` in the same call. Returns false when the agent is not connected
     * so the caller can map it to a 503.
     */
    fun sendDesiredState(
        server: ServerView,
        desired: DesiredStatus,
        nodeId: String = server.nodeId.toString(),
        force: Boolean = false,
        forceRestart: Boolean = false,
        noRestart: Boolean = false
    ): Boolean {
        val ok = gateway.sendToNode(nodeId, buildDesiredStateMessage(server, desired, force, forceRestart, noRestart))
        markDelivered(server.id, ok)
        return ok
    }

    /**
     * Runs [mutate] and, if it changed the server's runtime spec, flags a pending restart and
     * re-pushes the spec to a RUNNING server. Returns [mutate]'s result unchanged.
     */
    fun <T> reconcile(serverId: Uuid, mutate: () -> T): T {
        val before = serverRepository.findById(serverId)?.let { normalize(buildStartSpec(it)) }
        val result = mutate()
        val after = serverRepository.findById(serverId) ?: return result
        if (before == normalize(buildStartSpec(after))) return result
        // "Running" is intent OR a running agent report: a server whose intent was never recorded
        // but which the agent reports HEALTHY (e.g. adopted on reconnect) still needs the refreshed
        // spec pushed so its next restart applies the change.
        val running = DesiredStatus.fromDb(after.desiredStatus) == DesiredStatus.RUNNING ||
            ServerStatus.fromDb(after.status).isRunning
        if (running) {
            // sendDesiredState records spec_delivered=true/false; a failed push leaves the marker
            // pending so the next successful envelope can apply the spec.
            sendDesiredState(after, DesiredStatus.RUNNING)
            transaction { Server.findById(serverId)?.let { it.restartPending = true } }
        } else {
            // No push: the next start envelope carries the new spec, so it counts as delivered.
            transaction {
                Server.findById(serverId)?.let {
                    it.restartPending = true
                    it.specDelivered = true
                }
            }
        }
        return result
    }

    /** Flags a pending restart without touching the agent's stored spec (file-only changes). */
    fun restartRequired(serverId: Uuid) {
        transaction { Server.findById(serverId)?.let { it.restartPending = true } }
    }

    /** Records whether the agent is known to hold the server's current spec. */
    private fun markDelivered(serverId: Uuid, delivered: Boolean) {
        transaction { Server.findById(serverId)?.let { it.specDelivered = delivered } }
    }

    fun buildStartSpec(server: ServerView): StartContainerCommand {
        val id = server.id
        val image = deriveImage(server.serverType, server.itzgImageTag)
        val allVars = buildAllVars(server)
        // The mc-router routing label(s) — managed hostname + custom hostnames — derived here and
        // nowhere else, so every start path (user start/restart, reconnect re-push, migration,
        // data-dir refresh) produces the same value. Empty means "not routable": no
        // `mc-router.host` label is written, so a non-exposed server cannot be reached through
        // mc-router even if its id is known.
        val resolvedHostname = serverHostnames.mcRouterLabel(server)
            .orEmpty()
        val extraPortRows = extraPortRepository.findByServerId(id)
        val extraPortPb = extraPortRows.map { extra ->
            extraPortBinding {
                hostPort = extra.hostPort
                containerPort = extra.containerPort
                protocol = extra.protocol
                name = extra.name
            }
        }
        return startContainerCommand {
            serverId = id.toString()
            containerName = names.container(id.toString())
            stopCommand = server.stopCommand
            this.image = image
            envVars.putAll(allVars)
            this.publicHostname = resolvedHostname
            hostPort = server.hostPort
            memoryMb = server.memoryMb
            cpuLimitMillicores = server.cpuLimitMillicores
            proxyProtocol = server.proxyProtocol
            dockerNetwork = server.networkId
                ?.let { names.sharedNetwork(it.toString()) }
                ?: names.standaloneNetwork(id.toString())
            dataContainerPath = images.dataContainerPath(server.serverType)
            internalListenPort = server.containerListenPort ?: images.internalListenPort(server.serverType)
            containerProtocol = server.containerProtocol
            bedrockSignallingPort = if (server.bedrockEnabled) server.bedrockSignallingPort ?: 0 else 0
            serverName = server.name
            dataDirName = server.dataDirName ?: ""
            extraPorts.addAll(extraPortPb)
            containerUser = if (server.serverType.isPicolimbo) "1000:1000" else ""
        }
    }

    private fun buildDesiredStateMessage(server: ServerView, desired: DesiredStatus, force: Boolean, forceRestart: Boolean, noRestart: Boolean): MasterMessage {
        val (maxAttempts, windowSeconds) = restartBudgetProvider()
        return masterMessage {
            serverDesiredState = serverDesiredState {
                serverId = server.id.toString()
                this.desired = when (desired) {
                    DesiredStatus.RUNNING -> ServerDesiredState.Desired.RUNNING
                    DesiredStatus.STOPPED -> ServerDesiredState.Desired.STOPPED
                }
                this.spec = buildStartSpec(server)
                this.force = force
                this.forceRestart = forceRestart
                this.noRestart = noRestart
                this.restartBudget = restartBudget {
                    this.maxAttempts = maxAttempts
                    this.windowSeconds = windowSeconds
                }
                this.jvmMetrics = jvmMetricsPolicy {
                    this.enabled = server.jvmMetricsEnabled
                    this.pollIntervalSeconds = jvmMetricsPollIntervalProvider()
                }
            }
        }
    }

    private fun buildAllVars(server: ServerView): Map<String, String> {
        val id = server.id
        val isPicolimbo = server.serverType.isPicolimbo
        val isManual = server.configMode == "MANUAL"
        val dbEnvVars = envVarsRepository.getEnvVars(id)
            .associate { it.key to it.value }
        // JVM-flag env vars (USE_AIKAR_FLAGS, JVM_OPTS, ...) survive in MANUAL mode: they have no
        // server.properties equivalent, so itzg applies them regardless of OVERRIDE_SERVER_PROPERTIES.
        if (isPicolimbo) {
            // PicoLimbo is a native Rust binary — no itzg env vars apply.
            // Only user-defined env vars are passed through.
            return dbEnvVars
        }
        val modrinthProjects = modService.buildModrinthEnvVar(id)
        val isProxy = server.serverType.isProxy
        val isCustom = server.serverType.isCustom
        val systemVars = buildMap {
            put("EULA", "TRUE")
            put("TYPE", server.serverType.toDb())
            put("VERSION", if (isCustom) "LATEST" else server.mcVersion)
            // itzg/mc-proxy requires MINECRAFT_VERSION (not just VERSION) when MODRINTH_PROJECTS
            // is set, or its plugin-injection init aborts. Mirror VERSION for proxy types only.
            if (isProxy) put("MINECRAFT_VERSION", server.mcVersion)
            // Force the internal listen port so container port, mc-router label, and
            // healthcheck all agree across server types. Proxies (Velocity/BungeeCord/
            // Waterfall) listen on 25577; game servers on 25565. CUSTOM servers can declare
            // an override via container_listen_port. Overridable via per-server env var
            // (dbEnvVars wins on collision below).
            put(
                "SERVER_PORT",
                (server.containerListenPort ?: images.internalListenPort(server.serverType))
                    .toString()
            )
            put("MEMORY", "${defaultHeapMb(server.memoryMb)}M")
            if (modrinthProjects.isNotEmpty()) put("MODRINTH_PROJECTS", modrinthProjects)
            if (isProxy && !isManual) put("PATCH_DEFINITIONS", "/server/craftpanel-patch.json")
            // Backend forwarding patch (ADR-0003): master-owned, injected here rather than persisted
            // as a user env var. Honours MANUAL (#49) — no config is injected in manual mode.
            server.forwardingPatchFile?.takeIf { !isManual }
                ?.let { put("PATCH_DEFINITIONS", it) }
            if (isCustom) {
                val jar = server.customServerJar
                if (!jar.isNullOrBlank()) put("CUSTOM_SERVER", jar)
                if (server.disableHealthcheck) put("DISABLE_HEALTHCHECK", "true")
                if (server.forceRedownload) put("FORCE_REDOWNLOAD", "true")
            }
            // Manual mode is master-owned: never persisted to server_env_vars, always injected
            // fresh so itzg leaves server.properties alone.
            if (isManual) put("OVERRIDE_SERVER_PROPERTIES", "false")
        }
        return systemVars + dbEnvVars
    }

    private fun deriveImage(serverType: ServerType, tag: String) = images.deriveImage(serverType, tag)

    /**
     * Order-independent view of the spec so two consecutive builds of the same row compare equal.
     * The env map already compares order-independently; only the repeated extra-port field needs
     * normalizing (its DB read order is not guaranteed).
     */
    private fun normalize(cmd: StartContainerCommand): StartContainerCommand = cmd.toBuilder()
        .clearExtraPorts()
        .addAllExtraPorts(
            cmd.extraPortsList.sortedWith(
                compareBy({ it.protocol }, { it.hostPort }, { it.containerPort }, { it.name })
            )
        )
        .build()
}

/** Fixed JVM non-heap cost (Metaspace, thread stacks, code cache, entrypoint) reserved on top of the heap. */
private const val NON_HEAP_BASE_MB = 512

/** Per-mille of the container additionally reserved for heap-scaling non-heap memory (GC structures, direct buffers). */
private const val NON_HEAP_RATIO_PER_MILLE = 125

/**
 * Default heap size (MB) for a container with [memoryMb] of cgroup memory, emitted as itzg's
 * `MEMORY` env var.
 *
 * Deliberately non-linear. JVM non-heap memory is a roughly fixed cost plus a slice that grows
 * with the heap, so a single flat percentage fails at both ends: the JVM's own 25% default
 * starves big servers, while a high flat rate (previously 75%) leaves small containers no
 * headroom — Aikar's flags set `-Xms=-Xmx=MEMORY` with `AlwaysPreTouch`, committing the whole
 * heap at boot, so an over-large heap gets the container OOMKilled before the JVM can log.
 *
 * Reserves `NON_HEAP_BASE_MB + 12.5%` of the container for non-heap, capped at half the
 * container so tiny servers keep a usable heap. Net effect: heap is 50% for the smallest
 * servers and approaches ~87.5% as memory grows. A user-supplied `MEMORY` env var still wins
 * on collision (see `buildAllVars`).
 */
internal fun defaultHeapMb(memoryMb: Int): Int {
    if (memoryMb <= 0) return 0
    val reservedMb = NON_HEAP_BASE_MB + memoryMb * NON_HEAP_RATIO_PER_MILLE / 1000
    val overheadMb = minOf(reservedMb, memoryMb / 2)
    return memoryMb - overheadMb
}
