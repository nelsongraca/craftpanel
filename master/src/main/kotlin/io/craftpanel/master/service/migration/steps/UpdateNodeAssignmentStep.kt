package io.craftpanel.master.service.migration.steps

import io.craftpanel.master.database.entity.Server
import io.craftpanel.master.database.schema.Nodes
import io.craftpanel.master.service.migration.*
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

class UpdateNodeAssignmentStep : MigrationStep {

    override val stepNumber = 11
    override val description = "Update server node assignment in database"

    override suspend fun execute(plan: MigrationPlan, coord: MigrationCoordinator): StepResult = try {
        transaction { Server.findById(plan.serverId)?.let { it.nodeId = EntityID(plan.targetNodeId, Nodes) } }
        StepResult.Success
    } catch (e: Exception) {
        StepResult.Failure("DB update failed: ${e.message}")
    }
}
