package io.craftpanel.master.service.repo.impl

import io.craftpanel.master.database.schema.*
import io.craftpanel.master.service.repo.*
import io.craftpanel.master.service.repo.impl.*
import io.craftpanel.master.util.toUtcString
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.time.Instant
import kotlin.uuid.Uuid

class NodeRepositoryImpl : NodeRepository {

    override fun findById(id: Uuid): NodeRow? = transaction {
        Nodes.selectAll()
            .where { Nodes.id eq id }
            .firstOrNull()
            ?.toNodeRow()
    }

    override fun findByTokenHash(tokenHash: String): NodeRow? = transaction {
        Nodes.selectAll()
            .where { Nodes.tokenHash eq tokenHash }
            .firstOrNull()
            ?.toNodeRow()
    }

    override fun listAll(): List<NodeRow> = transaction {
        Nodes.selectAll()
            .map { it.toNodeRow() }
    }

    override fun listByIds(ids: List<Uuid>): List<NodeRow> = transaction {
        Nodes.selectAll()
            .where { Nodes.id inList ids }
            .map { it.toNodeRow() }
    }

    override fun calculateAllocatedRam(id: Uuid): Int = transaction {
        Servers.selectAll()
            .where { Servers.nodeId eq id }
            .sumOf { it[Servers.memoryMb] }
    }

    override fun calculateAllocatedCpuMillicores(id: Uuid): Int = transaction {
        Servers.selectAll()
            .where { Servers.nodeId eq id }
            .sumOf { it[Servers.cpuLimitMillicores] }
    }

    override fun getMetrics(nodeId: Uuid, limit: Int): List<NodeMetricsRow> = transaction {
        NodeMetrics.selectAll()
            .where { NodeMetrics.nodeId eq nodeId }
            .orderBy(NodeMetrics.recordedAt, SortOrder.DESC)
            .limit(limit)
            .map { it.toNodeMetricsRow() }
    }

    override fun getMetricsByRange(nodeId: Uuid, from: Instant, to: Instant): List<NodeMetricsRow> = transaction {
        val fromLdt = from.toLocalDateTime(TimeZone.UTC)
        val toLdt = to.toLocalDateTime(TimeZone.UTC)
        NodeMetrics.selectAll()
            .where {
                (NodeMetrics.nodeId eq nodeId) and
                    (NodeMetrics.recordedAt greaterEq fromLdt) and
                    (NodeMetrics.recordedAt lessEq toLdt)
            }
            .orderBy(NodeMetrics.recordedAt to SortOrder.ASC)
            .map { it.toNodeMetricsRow() }
    }

    override fun deleteMetricsOlderThan(cutoff: kotlin.time.Instant): Int = transaction {
        val cutoffLdt = cutoff.toLocalDateTime(TimeZone.UTC)
        NodeMetrics.deleteWhere { NodeMetrics.recordedAt less cutoffLdt }
    }
}

private fun ResultRow.toNodeMetricsRow() = NodeMetricsRow(
    id = this[NodeMetrics.id].value,
    nodeId = this[NodeMetrics.nodeId].value,
    recordedAt = this[NodeMetrics.recordedAt].toUtcString(),
    cpuPercent = this[NodeMetrics.cpuPercent],
    ramUsedMb = this[NodeMetrics.ramUsedMb],
    ramTotalMb = this[NodeMetrics.ramTotalMb],
    netInBytes = this[NodeMetrics.netInBytes],
    netOutBytes = this[NodeMetrics.netOutBytes],
    diskUsedBytes = this[NodeMetrics.diskUsedBytes],
    diskTotalBytes = this[NodeMetrics.diskTotalBytes]
)

private fun ResultRow.toNodeRow() = NodeRow(
    id = this[Nodes.id].value,
    displayName = this[Nodes.displayName],
    hostname = this[Nodes.hostname],
    publicIp = this[Nodes.publicIp],
    privateIp = this[Nodes.privateIp],
    tokenHash = this[Nodes.tokenHash],
    status = this[Nodes.status],
    health = this[Nodes.health],
    totalRamMb = this[Nodes.totalRamMb],
    totalCpuMillicores = this[Nodes.totalCpuMillicores],
    systemRamUsedMb = this[Nodes.systemRamUsedMb],
    reservedRamMb = this[Nodes.reservedRamMb],
    portRangeStart = this[Nodes.portRangeStart],
    portRangeEnd = this[Nodes.portRangeEnd],
    swarmActive = this[Nodes.swarmActive],
    agentVersion = this[Nodes.agentVersion],
    lastSeenAt = this[Nodes.lastSeenAt]?.toUtcString(),
    createdAt = this[Nodes.createdAt].toUtcString(),
    updatedAt = this[Nodes.updatedAt].toUtcString(),
    reservedCpuMillicores = this[Nodes.reservedCpuMillicores],
    systemCpuPercent = this[Nodes.systemCpuPercent]
)
