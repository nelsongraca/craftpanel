package io.craftpanel.master.service

import io.craftpanel.master.database.entity.Node
import io.craftpanel.master.domain.NodeHealth
import io.craftpanel.master.domain.NodeStatus
import io.craftpanel.master.service.repo.*
import io.craftpanel.proto.masterMessage
import io.craftpanel.proto.recreateRouterCommand
import io.craftpanel.proto.recreateTraefikCommand
import io.craftpanel.proto.shutdownCommand
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.time.Instant

@Serializable
data class NodeResponse(
    val id: String,
    @SerialName("display_name") val displayName: String,
    val hostname: String,
    @SerialName("public_ip") val publicIp: String,
    @SerialName("private_ip") val privateIp: String,
    val status: NodeStatus,
    val health: NodeHealth,
    @SerialName("total_ram_mb") val totalRamMb: Int,
    @SerialName("total_cpu_millicores") val totalCpuMillicores: Int,
    @SerialName("allocated_ram_mb") val allocatedRamMb: Int,
    @SerialName("allocated_cpu_millicores") val allocatedCpuMillicores: Int,
    @SerialName("system_ram_used_mb") val systemRamUsedMb: Int?,
    @SerialName("reserved_ram_mb") val reservedRamMb: Int,
    @SerialName("reserved_cpu_millicores") val reservedCpuMillicores: Int,
    @SerialName("system_cpu_percent") val systemCpuPercent: Double?,
    @SerialName("port_range_start") val portRangeStart: Int,
    @SerialName("port_range_end") val portRangeEnd: Int,
    @SerialName("agent_version") val agentVersion: String?,
    @SerialName("last_seen_at") val lastSeenAt: String?,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
    // True when the agent reports a pre-pulled newer mc-router image awaiting an explicit recreate.
    @SerialName("router_update_available") val routerUpdateAvailable: Boolean = false,
    @SerialName("traefik_running") val traefikRunning: Boolean,
    @SerialName("traefik_update_available") val traefikUpdateAvailable: Boolean,
    @SerialName("traefik_http_port") val traefikHttpPort: Int
)

@Serializable
data class PatchNodeRequest(
    @SerialName("display_name") val displayName: String? = null,
    @SerialName("port_range_start") val portRangeStart: Int? = null,
    @SerialName("port_range_end") val portRangeEnd: Int? = null
)

@Serializable
data class NodeMetricsResponse(
    val timestamps: List<String>,
    @SerialName("cpu_percent") val cpuPercent: List<Double>,
    @SerialName("ram_used_mb") val ramUsedMb: List<Int>,
    @SerialName("ram_total_mb") val ramTotalMb: List<Int>,
    @SerialName("net_in_bytes") val netInBytes: List<Long>,
    @SerialName("net_out_bytes") val netOutBytes: List<Long>,
    @SerialName("disk_used_bytes") val diskUsedBytes: List<Long>,
    @SerialName("disk_total_bytes") val diskTotalBytes: List<Long>
)

class NodeService(
    private val gateway: AgentGateway,
    private val nodeRepository: NodeRepository,
    private val serverRepository: ServerRepository,
    private val nodeRegistrationService: NodeRegistrationService,
    private val routerStatusStore: RouterStatusStore,
    private val traefikStatusStore: TraefikStatusStore = TraefikStatusStore()
) {

    fun listNodes(): List<NodeResponse> = nodeRepository.listAll()
        .map { node ->
            val ram = nodeRepository.calculateAllocatedRam(node.id)
            val cpu = nodeRepository.calculateAllocatedCpuMillicores(node.id)
            node.toNodeResponse(
                ram,
                cpu,
                routerStatusStore.get(node.id.toString())?.updateAvailable == true,
                traefikStatusStore.get(node.id.toString())
            )
        }

    fun getNode(id: kotlin.uuid.Uuid): NodeResponse {
        val node = nodeRepository.findById(id) ?: throw NotFoundException("Node not found")
        val ram = nodeRepository.calculateAllocatedRam(id)
        val cpu = nodeRepository.calculateAllocatedCpuMillicores(id)
        return node.toNodeResponse(
            ram,
            cpu,
            routerStatusStore.get(id.toString())?.updateAvailable == true,
            traefikStatusStore.get(id.toString())
        )
    }

    fun trustNode(id: kotlin.uuid.Uuid) {
        val node = nodeRepository.findById(id) ?: throw NotFoundException("Node not found")
        if (node.status == "ACTIVE") throw ConflictException("Node is already active")
        transaction {
            Node.findById(id)
                ?.let {
                    it.status = NodeStatus.ACTIVE.toDb()
                    it.health = NodeHealth.UNREACHABLE.name
                }
        }
    }

    fun rejectNode(id: kotlin.uuid.Uuid) {
        val node = nodeRepository.findById(id) ?: throw NotFoundException("Node not found")
        if (node.status == "ACTIVE") throw ConflictException("Cannot reject an active node")
        transaction {
            Node.findById(id)
                ?.let { it.status = NodeStatus.REJECTED.name }
        }
    }

    fun rotateToken(id: kotlin.uuid.Uuid): String {
        if (nodeRepository.findById(id) == null) throw NotFoundException("Node not found")
        val raw = nodeRegistrationService.mintKey()
        val hash = nodeRegistrationService.hashKey(raw)
        transaction {
            Node.findById(id)
                ?.let { it.tokenHash = hash }
        }
        return raw
    }

    fun shutdownNode(id: kotlin.uuid.Uuid) {
        if (nodeRepository.findById(id) == null) throw NotFoundException("Node not found")
        val msg = masterMessage { shutdown = shutdownCommand { timeoutSeconds = 30 } }
        if (!gateway.sendToNode(id.toString(), msg)) throw BadGatewayException("Agent not connected")
    }

    /**
     * Explicit operator action: recreate the node's mc-router now, applying a pre-pulled newer image
     * at a chosen downtime. The agent never restarts a healthy router implicitly.
     */
    fun recreateRouter(id: kotlin.uuid.Uuid) {
        if (nodeRepository.findById(id) == null) throw NotFoundException("Node not found")
        val msg = masterMessage { recreateRouter = recreateRouterCommand {} }
        if (!gateway.sendToNode(id.toString(), msg)) throw BadGatewayException("Agent not connected")
    }

    /** Explicit operator action: recreate the managed Traefik container now. */
    fun recreateTraefik(id: kotlin.uuid.Uuid) {
        if (nodeRepository.findById(id) == null) throw NotFoundException("Node not found")
        val msg = masterMessage { recreateTraefik = recreateTraefikCommand {} }
        if (!gateway.sendToNode(id.toString(), msg)) throw BadGatewayException("Agent not connected")
    }

    fun updateNode(id: kotlin.uuid.Uuid, req: PatchNodeRequest) {
        val node = nodeRepository.findById(id) ?: throw NotFoundException("Node not found")
        val newStart = req.portRangeStart ?: node.portRangeStart
        val newEnd = req.portRangeEnd ?: node.portRangeEnd
        if (newStart >= newEnd) throw UnprocessableException("Port range start must be less than end")
        transaction {
            Node.findById(id)
                ?.let {
                    it.displayName = req.displayName ?: it.displayName
                    it.portRangeStart = newStart
                    it.portRangeEnd = newEnd
                }
        }
    }

    fun decommissionNode(id: kotlin.uuid.Uuid) {
        val node = nodeRepository.findById(id) ?: throw NotFoundException("Node not found")
        if (node.status != "ACTIVE" && node.status != "PENDING") throw ConflictException("Node cannot be decommissioned")
        if (serverRepository.countByNodeId(id) > 0) throw ConflictException("Node has active servers")
        transaction {
            Node.findById(id)
                ?.let { it.status = NodeStatus.DECOMMISSIONED.name }
        }
    }

    fun getNodeMetrics(id: kotlin.uuid.Uuid, limit: Int): NodeMetricsResponse = getNodeMetrics(id, from = null, to = null, limit = limit)

    fun getNodeMetrics(id: kotlin.uuid.Uuid, from: Instant, to: Instant): NodeMetricsResponse = getNodeMetrics(id, from = from, to = to, limit = 60)

    private fun getNodeMetrics(id: kotlin.uuid.Uuid, from: Instant?, to: Instant?, limit: Int): NodeMetricsResponse {
        if (nodeRepository.findById(id) == null) throw NotFoundException("Node not found")
        val metrics = if (from != null && to != null) {
            nodeRepository.getMetricsByRange(id, from, to)
        } else {
            nodeRepository.getMetrics(id, limit)
                .reversed()
        }
        return NodeMetricsResponse(
            timestamps = metrics.map { it.recordedAt },
            cpuPercent = metrics.map { it.cpuPercent },
            ramUsedMb = metrics.map { it.ramUsedMb },
            ramTotalMb = metrics.map { it.ramTotalMb },
            netInBytes = metrics.map { it.netInBytes },
            netOutBytes = metrics.map { it.netOutBytes },
            diskUsedBytes = metrics.map { it.diskUsedBytes },
            diskTotalBytes = metrics.map { it.diskTotalBytes }
        )
    }
}

private fun NodeRow.toNodeResponse(allocatedRamMb: Int, allocatedCpuMillicores: Int, routerUpdateAvailable: Boolean, traefikStatus: TraefikStatus?) = NodeResponse(
    id = id.toString(),
    displayName = displayName,
    hostname = hostname,
    publicIp = publicIp,
    privateIp = privateIp,
    status = NodeStatus.fromDb(status),
    health = NodeHealth.valueOf(health),
    totalRamMb = totalRamMb,
    totalCpuMillicores = totalCpuMillicores,
    allocatedRamMb = allocatedRamMb,
    allocatedCpuMillicores = allocatedCpuMillicores,
    systemRamUsedMb = systemRamUsedMb,
    reservedRamMb = reservedRamMb,
    reservedCpuMillicores = reservedCpuMillicores,
    systemCpuPercent = systemCpuPercent,
    portRangeStart = portRangeStart,
    portRangeEnd = portRangeEnd,
    agentVersion = agentVersion,
    lastSeenAt = lastSeenAt,
    createdAt = createdAt,
    updatedAt = updatedAt,
    routerUpdateAvailable = routerUpdateAvailable,
    traefikRunning = traefikStatus?.running == true,
    traefikUpdateAvailable = traefikStatus?.updateAvailable == true,
    traefikHttpPort = traefikStatus?.httpPort ?: TraefikStatus.DEFAULT_HTTP_PORT
)
