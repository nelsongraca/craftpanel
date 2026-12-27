package io.craftpanel.master.service

import io.craftpanel.common.ContainerNames
import io.craftpanel.common.ServerPaths
import io.craftpanel.master.database.entity.Server
import io.craftpanel.master.database.schema.ServerNetworks
import io.craftpanel.master.dns.DnsProvider
import io.craftpanel.master.domain.DesiredStatus
import io.craftpanel.master.domain.ServerStatus
import io.craftpanel.master.domain.ServerType
import io.craftpanel.master.domain.synthesizeStatus
import io.craftpanel.master.service.repo.ModRepository
import io.craftpanel.master.service.repo.NetworkRepository
import io.craftpanel.master.service.repo.NodeRepository
import io.craftpanel.master.service.repo.ProxyBackendRepository
import io.craftpanel.master.service.repo.ServerExtraPortRepository
import io.craftpanel.master.service.repo.ServerRepository
import io.craftpanel.master.service.repo.ServerView
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.slf4j.LoggerFactory
import kotlin.uuid.Uuid

class ServerService(
    private val gateway: AgentGateway,
    private val networkService: NetworkService? = null,
    private val dnsProvider: (() -> DnsProvider?)? = null,
    private val containerNamePrefix: String = ContainerNames.DEFAULT_PREFIX,
    private val serverRepository: ServerRepository,
    private val nodeRepository: NodeRepository,
    private val networkRepository: NetworkRepository,
    private val settingsProvider: SettingsProvider,
    private val specSync: ServerSpecSync,
    private val modRepository: ModRepository,
    private val proxyBackendRepository: ProxyBackendRepository,
    private val cloneDataService: CloneDataService,
    private val extraPortRepository: ServerExtraPortRepository? = null
) {

    private val log = LoggerFactory.getLogger(ServerService::class.java)
    private val names = ContainerNames(containerNamePrefix)
    private val capacityChecker = ResourceCapacityChecker(serverRepository)

    fun updateServer(
        id: Uuid,
        displayName: String?,
        description: String?,
        networkId: String?,
        mcVersion: String?,
        itzgImageTag: String?,
        customServerJar: String? = null,
        containerListenPort: Int? = null,
        containerProtocol: String? = null,
        disableHealthcheck: Boolean? = null,
        forceRedownload: Boolean? = null,
        jvmMetricsEnabled: Boolean? = null,
        serverType: ServerType? = null,
        bedrockEnabled: Boolean? = null,
        bedrockSignallingPort: Int? = null
    ) {
        val newNetworkId: Uuid? = networkId?.ifEmpty { null }
            ?.let { parseUuid(it) ?: throw UnprocessableException("Invalid network_id") }

        val serverRow = serverRepository.findById(id) ?: throw NotFoundException("Server not found")
        val currentType = serverRow.serverType
        val targetType = serverType ?: currentType
        val changingType = targetType != currentType
        if (changingType) requireTypeChangeAllowed(id, currentType, targetType, serverRow)

        val effectiveJar = customServerJar ?: serverRow.customServerJar
        if (targetType.isCustom && effectiveJar.isNullOrBlank()) {
            throw UnprocessableException("custom_server_jar is required for CUSTOM server type")
        }
        if (targetType.isPicolimbo && !effectiveJar.isNullOrBlank()) {
            throw UnprocessableException("custom_server_jar is not supported for PICOLIMBO server type")
        }
        if (containerPortProvidedOrInvalid(containerListenPort)) {
            throw UnprocessableException("container_listen_port must be between 1 and 65535")
        }
        val normalizedProtocol = containerProtocol?.let { validateContainerProtocol(it) }

        val effectiveListenPort = containerListenPort
            ?: serverRow.containerListenPort
            ?: defaultContainerListenPort(targetType)
        val effectiveBedrockEnabled = bedrockEnabled ?: serverRow.bedrockEnabled
        val effectiveBedrockPort = when {
            !effectiveBedrockEnabled -> null
            bedrockSignallingPort != null -> bedrockSignallingPort
            else -> serverRow.bedrockSignallingPort
        }
        validateBedrockSignalling(
            enabled = effectiveBedrockEnabled,
            signallingPort = effectiveBedrockPort,
            listenPort = effectiveListenPort,
            extraPorts = extraPortRepository?.findByServerId(id)
                ?.map { BedrockPortMapping(it.containerPort, it.protocol) }
                .orEmpty()
        )

        if (newNetworkId != null) {
            networkService?.requireSingleNodeForNetwork(newNetworkId, serverRow.nodeId, excludeServerId = id)
            if (networkRepository.findById(newNetworkId) == null) {
                throw UnprocessableException("Network not found")
            }
        }

        specSync.reconcile(id) {
            transaction {
                val e = Server.findById(id) ?: return@transaction
                if (networkId != null && newNetworkId == null) {
                    e.networkId = null
                }
                if (displayName != null) e.displayName = displayName
                val cleanDesc = description?.ifEmpty { null }
                if (cleanDesc != null) e.description = cleanDesc
                if (newNetworkId != null) e.networkId = EntityID(newNetworkId, ServerNetworks)

                if (changingType) {
                    // Reset type-exclusive fields to the new type's defaults; explicit request
                    // overrides below win.
                    e.serverType = targetType.toDb()
                    if (!targetType.isCustom) e.customServerJar = null
                    if (containerListenPort == null) e.containerListenPort = null
                    e.configMode = if (targetType.isCustom || targetType.isPicolimbo) "MANUAL" else "MANAGED"
                    e.stopCommand = if (targetType.isProxy) "end" else "stop"
                    e.jvmMetricsEnabled = !targetType.isPicolimbo
                    if (currentType.isProxy && !targetType.isProxy) {
                        e.proxyMotd = null
                        e.proxyMaxPlayers = null
                        e.proxyForwardingMode = null
                        e.proxyProtocol = false
                        e.forwardingSecretEnc = null
                    }
                    if (!BackendForwarding.isEligible(targetType)) e.forwardingPatchFile = null
                }

                if (mcVersion != null) e.mcVersion = mcVersion
                if (itzgImageTag != null) e.itzgImageTag = itzgImageTag
                if (customServerJar != null) e.customServerJar = customServerJar.ifBlank { null }
                if (containerListenPort != null) e.containerListenPort = containerListenPort
                if (bedrockEnabled != null) {
                    e.bedrockEnabled = bedrockEnabled
                    if (!bedrockEnabled) e.bedrockSignallingPort = null
                }
                if (bedrockSignallingPort != null && effectiveBedrockEnabled) {
                    e.bedrockSignallingPort = bedrockSignallingPort
                }
                if (normalizedProtocol != null) {
                    // The host port is stable across this update, so keep the registry's protocol
                    // rows in step with the mapping: BOTH owns one row per transport, and dropping
                    // back to a single protocol must release the other row.
                    if (normalizedProtocol != serverRow.containerProtocol) {
                        ServerPortRegistry.replace(serverRow.nodeId, id, serverRow.hostPort, normalizedProtocol)
                    }
                    e.containerProtocol = normalizedProtocol
                }
                if (disableHealthcheck != null) e.disableHealthcheck = disableHealthcheck
                if (forceRedownload != null) e.forceRedownload = forceRedownload
                if (jvmMetricsEnabled != null) e.jvmMetricsEnabled = jvmMetricsEnabled
            }
        }
    }

    /**
     * Guardrails for changing a server's type: the server must be settled (stopped), the new type
     * must not orphan proxy/backend wiring, and it must not invalidate installed mods/plugins.
     */
    private fun requireTypeChangeAllowed(id: Uuid, currentType: ServerType, targetType: ServerType, serverRow: ServerView) {
        val displayed = synthesizeStatus(DesiredStatus.fromDb(serverRow.desiredStatus), ServerStatus.fromDb(serverRow.status))
        if (displayed != ServerStatus.STOPPED && displayed != ServerStatus.CRASH_LOOPED) {
            throw ConflictException("Server must be STOPPED before changing its type")
        }

        if (currentType.isProxy && !targetType.isProxy && proxyBackendRepository.listProxyBackends(id).isNotEmpty()) {
            throw ConflictException("Remove the proxy's backends before changing it to a non-proxy type")
        }
        if (proxyBackendRepository.findProxyServersForBackend(id).isNotEmpty() && !BackendForwarding.isEligible(targetType)) {
            throw ConflictException("Server is a backend of a proxy; the new type does not support forwarding")
        }
        if (currentType.artifactKind != targetType.artifactKind && modRepository.listMods(id).any { it.enabled }) {
            throw ConflictException(
                "Remove the server's mods/plugins before changing from $currentType to $targetType"
            )
        }
    }

    private fun containerPortProvidedOrInvalid(containerListenPort: Int?): Boolean = containerListenPort != null && (containerListenPort <= 0 || containerListenPort > 65535)

    /**
     * Admin override for the `servers/<name>` data directory. Null/blank clears the override.
     * No rename is performed — the directory must already hold the data (or be created empty on
     * next start). After saving, the node's override snapshot is re-pushed so even stopped servers
     * resolve the new path; a running container is flagged restart-pending and picks up the new bind
     * mount on the next start/restart (never restarted out from under players).
     */
    fun updateDataDirName(id: Uuid, dataDirName: String?): ServerView {
        val server = serverRepository.findById(id) ?: throw NotFoundException("Server not found")
        val clean = dataDirName?.trim()?.ifEmpty { null }
        if (clean != null) {
            if (!ServerPaths.isValidDataDirName(clean)) {
                throw UnprocessableException("Invalid data directory name")
            }
            val clash = serverRepository.listByNodeId(server.nodeId)
                .any { it.id != id && it.dataDirName == clean }
            if (clash) throw ConflictException("Data directory name already in use on this node")
        }

        specSync.reconcile(id) {
            transaction { Server.findById(id)?.let { it.dataDirName = clean } }
        }
        val updated = serverRepository.findById(id) ?: throw NotFoundException("Server not found")

        gateway.rebuildSymlinks(updated.nodeId.toString())
        return updated
    }

    suspend fun deleteServer(id: Uuid) {
        val existing = serverRepository.findById(id) ?: throw NotFoundException("Server not found")
        // Guard on the synthesized status, not the reported one: a start request sets desired=RUNNING
        // before the agent has reported anything, so a "STARTING" server (reported STOPPED) must not
        // be deletable. CRASH_LOOPED is a settled terminal state (the container is stopped and the
        // agent has stopped restarting it), so it is safe to delete too.
        val displayed = synthesizeStatus(DesiredStatus.fromDb(existing.desiredStatus), ServerStatus.fromDb(existing.status))
        if (displayed != ServerStatus.STOPPED && displayed != ServerStatus.CRASH_LOOPED) {
            throw ConflictException("Server must be STOPPED before deletion")
        }

        // Stop an in-flight data copy and close its receiver container / port before the row
        // (and its CASCADE'd job rows) disappear.
        cloneDataService.cancelFor(id)

        val recordId = existing.dnsRecordId
        if (recordId != null) {
            val provider = dnsProvider?.invoke()
                ?: throw ConflictException("Cannot delete server with DNS record: DNS provider not configured")
            val zoneId = settingsProvider.current().dnsZoneId
                ?: throw ConflictException("Cannot delete server with DNS record: no DNS zone configured")
            runCatching { provider.deleteARecord(zoneId, recordId) }
                .onFailure { log.warn("Failed to delete DNS record $recordId during server delete", it) }
        }

        val nodeId = existing.nodeId.toString()
        gateway.sendToNode(
            nodeId,
            ContainerLifecycle.removeContainerMessage(
                containerName = names.container(id.toString()),
                serverId = id.toString(),
                force = true,
                deleteData = true,
                serverName = existing.name
            )
        )

        transaction {
            // Every child table (ports, mods, jobs, migrations, env vars, backups, container metrics,
            // proxy backends) declares ON DELETE CASCADE, so deleting the server row removes them.
            Server.findById(id)
                ?.delete()
        }
    }

    fun updateResources(id: Uuid, memoryMb: Int, cpuLimitMillicores: Int, itzgImageTag: String?) {
        if (memoryMb <= 0) throw UnprocessableException("memory_mb must be positive")
        if (cpuLimitMillicores < 0) throw UnprocessableException("cpu_limit_millicores must be non-negative")
        val existing = serverRepository.findById(id) ?: throw NotFoundException("Server not found")
        val nodeKotlinId = existing.nodeId
        val node = nodeRepository.findById(nodeKotlinId) ?: throw UnprocessableException("Node not found")
        when (capacityChecker.check(node, excludeServerId = id, memoryMb = memoryMb, cpuLimitMillicores = cpuLimitMillicores)) {
            CapacityResult.InsufficientRam -> throw ConflictException("Insufficient RAM capacity on node")
            CapacityResult.InsufficientCpu -> throw ConflictException("Insufficient CPU capacity on node")
            CapacityResult.Ok -> {}
        }
        specSync.reconcile(id) {
            transaction {
                val e = Server.findById(id) ?: return@transaction
                e.memoryMb = memoryMb
                e.cpuLimitMillicores = cpuLimitMillicores
                if (itzgImageTag != null) e.itzgImageTag = itzgImageTag
            }
        }
    }

    fun updateExpiration(id: Uuid, expiresAt: String?): ServerView {
        serverRepository.findById(id) ?: throw NotFoundException("Server not found")
        val expiryLocal = parseExpiresAt(expiresAt)
        transaction {
            Server.findById(id)?.let { it.expiresAt = expiryLocal }
        }
        return serverRepository.findById(id) ?: throw NotFoundException("Server not found")
    }

    fun updateDisabled(id: Uuid, disabled: Boolean): ServerView {
        serverRepository.findById(id) ?: throw NotFoundException("Server not found")
        transaction {
            Server.findById(id)?.let { it.disabled = disabled }
        }
        return serverRepository.findById(id) ?: throw NotFoundException("Server not found")
    }
}
