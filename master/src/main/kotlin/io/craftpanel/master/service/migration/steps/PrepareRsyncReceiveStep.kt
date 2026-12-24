package io.craftpanel.master.service.migration.steps

import io.craftpanel.master.service.migration.*
import io.craftpanel.master.service.rsync.RsyncTransferException
import kotlin.time.Duration.Companion.seconds

class PrepareRsyncReceiveStep : MigrationStep {

    override val stepNumber = 2
    override val description = "Prepare rsync receiver on target node"

    override suspend fun execute(plan: MigrationPlan, coord: MigrationCoordinator): StepResult = try {
        coord.rsyncSession(plan).prepareReceiver(60.seconds)
        StepResult.Success
    } catch (e: RsyncTransferException) {
        StepResult.Failure(e.message ?: "Failed to prepare rsync receiver")
    }
}
