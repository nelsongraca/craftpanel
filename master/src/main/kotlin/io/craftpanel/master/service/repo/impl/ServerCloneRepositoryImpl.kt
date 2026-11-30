package io.craftpanel.master.service.repo.impl

import io.craftpanel.master.database.entity.ServerClone
import io.craftpanel.master.database.schema.Nodes
import io.craftpanel.master.database.schema.ServerClones
import io.craftpanel.master.database.schema.Servers
import io.craftpanel.master.service.repo.ServerCloneRepository
import io.craftpanel.master.service.repo.ServerCloneRow
import io.craftpanel.master.util.toUtcString
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Clock
import kotlin.uuid.Uuid

class ServerCloneRepositoryImpl : ServerCloneRepository {

    override fun create(serverId: Uuid, sourceServerId: Uuid, sourceNodeId: Uuid, targetNodeId: Uuid, mode: String, includePatterns: String, excludePatterns: String): ServerCloneRow = transaction {
        val entity = ServerClone.new {
            this.serverId = EntityID(serverId, Servers)
            this.sourceServerId = sourceServerId
            this.sourceNodeId = EntityID(sourceNodeId, Nodes)
            this.targetNodeId = EntityID(targetNodeId, Nodes)
            this.status = RUNNING
            this.mode = mode
            this.includePatterns = includePatterns
            this.excludePatterns = excludePatterns
            this.createdAt = Clock.System.now()
                .toLocalDateTime(TimeZone.UTC)
        }
        ServerClones.selectAll()
            .where { ServerClones.id eq entity.id }
            .first()
            .toRow()
    }

    override fun findById(id: Uuid): ServerCloneRow? = transaction {
        ServerClones.selectAll()
            .where { ServerClones.id eq id }
            .firstOrNull()
            ?.toRow()
    }

    override fun findActiveForServer(serverId: Uuid): ServerCloneRow? = transaction {
        ServerClones.selectAll()
            .where { (ServerClones.serverId eq serverId) and (ServerClones.status eq RUNNING) }
            .firstOrNull()
            ?.toRow()
    }

    override fun findLatestForServer(serverId: Uuid): ServerCloneRow? = transaction {
        ServerClones.selectAll()
            .where { ServerClones.serverId eq serverId }
            .orderBy(ServerClones.createdAt, SortOrder.DESC)
            .firstOrNull()
            ?.toRow()
    }

    override fun findAllActive(): List<ServerCloneRow> = transaction {
        ServerClones.selectAll()
            .where { ServerClones.status eq RUNNING }
            .map { it.toRow() }
    }

    override fun updateStatus(id: Uuid, status: String, error: String?) = transaction {
        ServerClones.update({ ServerClones.id eq id }) {
            it[ServerClones.status] = status
            it[ServerClones.error] = error
            it[ServerClones.completedAt] =
                if (status != RUNNING) Clock.System.now().toLocalDateTime(TimeZone.UTC) else null
        }
        Unit
    }

    override fun cancelActiveForServer(serverId: Uuid, reason: String) = transaction {
        ServerClones.update({ (ServerClones.serverId eq serverId) and (ServerClones.status eq RUNNING) }) {
            it[ServerClones.status] = FAILED
            it[ServerClones.error] = reason
            it[ServerClones.completedAt] = Clock.System.now().toLocalDateTime(TimeZone.UTC)
        }
        Unit
    }

    private companion object {
        const val RUNNING = "RUNNING"
        const val FAILED = "FAILED"
    }
}

private fun ResultRow.toRow() = ServerCloneRow(
    id = this[ServerClones.id].value,
    serverId = this[ServerClones.serverId].value,
    sourceServerId = this[ServerClones.sourceServerId],
    sourceNodeId = this[ServerClones.sourceNodeId].value,
    targetNodeId = this[ServerClones.targetNodeId].value,
    status = this[ServerClones.status],
    mode = this[ServerClones.mode],
    includePatterns = this[ServerClones.includePatterns],
    excludePatterns = this[ServerClones.excludePatterns],
    error = this[ServerClones.error],
    createdAt = this[ServerClones.createdAt].toUtcString(),
    completedAt = this[ServerClones.completedAt]?.toUtcString()
)
