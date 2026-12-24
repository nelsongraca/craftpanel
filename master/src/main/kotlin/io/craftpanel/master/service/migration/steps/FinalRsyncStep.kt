package io.craftpanel.master.service.migration.steps

import io.craftpanel.master.domain.MigrationStatus
import io.craftpanel.master.service.MigrationEvent
import io.craftpanel.master.service.migration.*
import io.craftpanel.master.service.rsync.RsyncTransferException
import kotlin.time.Duration.Companion.seconds

class FinalRsyncStep : MigrationStep {

    override val stepNumber = 6
    override val description = "Final rsync pass (delta sync, source stopped)"

    override suspend fun execute(plan: MigrationPlan, coord: MigrationCoordinator): StepResult = try {
        coord.rsyncSession(plan).runPass(
            isFinalPass = true,
            timeout = 600.seconds,
            onProgress = { progress ->
                coord.emit(MigrationEvent.RsyncProgress(true, progress.percentComplete, progress.bytesTransferred, progress.phase))
            }
        )
        coord.updateStatus(plan, MigrationStatus.CUTTING_OVER)
        StepResult.Success
    } catch (e: RsyncTransferException) {
        coord.restartSource(plan)
        StepResult.Failure("Final rsync failed: ${e.message}")
    }
}
