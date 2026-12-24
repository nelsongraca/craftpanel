package io.craftpanel.master.service.migration.steps

import io.craftpanel.master.domain.MigrationStatus
import io.craftpanel.master.service.MigrationEvent
import io.craftpanel.master.service.migration.*
import io.craftpanel.master.service.rsync.RsyncTransferException
import kotlin.time.Duration.Companion.seconds

class InitialRsyncStep : MigrationStep {

    override val stepNumber = 3
    override val description = "Initial rsync pass (live data sync)"

    override suspend fun execute(plan: MigrationPlan, coord: MigrationCoordinator): StepResult {
        // Guard the source from autonomous crash-restart for the whole sync window before the
        // first transfer command reaches the source agent (ordering on the control stream).
        coord.guardSource(plan)
        return try {
            coord.rsyncSession(plan).runPass(
                isFinalPass = false,
                timeout = 3600.seconds,
                onProgress = { progress ->
                    coord.emit(MigrationEvent.RsyncProgress(false, progress.percentComplete, progress.bytesTransferred, progress.phase))
                }
            )
            coord.updateStatus(plan, MigrationStatus.SYNCING)
            StepResult.Success
        } catch (e: RsyncTransferException) {
            StepResult.Failure("Initial rsync failed: ${e.message}")
        }
    }
}
