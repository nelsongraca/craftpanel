package io.craftpanel.master.service.repo

import kotlin.uuid.Uuid

data class ServerCloneRow(
    val id: Uuid,
    val serverId: Uuid,
    val sourceServerId: Uuid,
    val sourceNodeId: Uuid,
    val targetNodeId: Uuid,
    val status: String,
    val mode: String,
    val includePatterns: String,
    val excludePatterns: String,
    val error: String?,
    val createdAt: String,
    val completedAt: String?
)

interface ServerCloneRepository {

    fun create(serverId: Uuid, sourceServerId: Uuid, sourceNodeId: Uuid, targetNodeId: Uuid, mode: String, includePatterns: String, excludePatterns: String): ServerCloneRow

    fun findById(id: Uuid): ServerCloneRow?

    fun findActiveForServer(serverId: Uuid): ServerCloneRow?

    /** All active jobs, for list-page badges without an N+1 query. */
    fun findAllActive(): List<ServerCloneRow>

    fun findLatestForServer(serverId: Uuid): ServerCloneRow?

    fun updateStatus(id: Uuid, status: String, error: String? = null)

    /** Marks every active job for [serverId] failed; used when the server is deleted. */
    fun cancelActiveForServer(serverId: Uuid, reason: String)
}
