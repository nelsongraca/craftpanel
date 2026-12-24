package io.craftpanel.master.service.migration.steps

import io.craftpanel.master.service.migration.*

class AllocateRsyncPortStep : MigrationStep {

    override val stepNumber = 1
    override val description = "Allocate rsync port on target node"

    override suspend fun execute(plan: MigrationPlan, coord: MigrationCoordinator): StepResult = try {
        coord.rsyncSession(plan).allocatePort()
        StepResult.Success
    } catch (e: Exception) {
        StepResult.Failure("Port allocation failed: ${e.message}")
    }
}
