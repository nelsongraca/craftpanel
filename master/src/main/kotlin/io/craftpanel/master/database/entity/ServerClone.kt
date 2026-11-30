package io.craftpanel.master.database.entity

import io.craftpanel.master.database.schema.ServerClones
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.dao.UuidEntity
import org.jetbrains.exposed.v1.dao.UuidEntityClass
import kotlin.uuid.Uuid

class ServerClone(id: EntityID<Uuid>) : UuidEntity(id) {
    companion object : UuidEntityClass<ServerClone>(ServerClones)

    var serverId by ServerClones.serverId
    var sourceServerId by ServerClones.sourceServerId
    var sourceNodeId by ServerClones.sourceNodeId
    var targetNodeId by ServerClones.targetNodeId
    var status by ServerClones.status
    var mode by ServerClones.mode
    var includePatterns by ServerClones.includePatterns
    var excludePatterns by ServerClones.excludePatterns
    var error by ServerClones.error
    var createdAt by ServerClones.createdAt
    var completedAt by ServerClones.completedAt
}
