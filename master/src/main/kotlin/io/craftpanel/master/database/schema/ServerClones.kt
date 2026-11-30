package io.craftpanel.master.database.schema

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.dao.id.UuidTable
import org.jetbrains.exposed.v1.datetime.datetime

object ServerClones : UuidTable("server_clones") {
    val serverId = reference("server_id", Servers, onDelete = ReferenceOption.CASCADE)
    val sourceServerId = uuid("source_server_id")
    val sourceNodeId = reference("source_node_id", Nodes, onDelete = ReferenceOption.CASCADE)
    val targetNodeId = reference("target_node_id", Nodes, onDelete = ReferenceOption.CASCADE)
    val status = varchar("status", 15) // RUNNING | COMPLETED | FAILED
    val mode = varchar("mode", 10) // all | config | custom
    val includePatterns = text("include_patterns") // newline-separated rsync patterns
    val excludePatterns = text("exclude_patterns")
    val error = text("error").nullable()
    val createdAt = datetime("created_at")
    val completedAt = datetime("completed_at").nullable()
}
