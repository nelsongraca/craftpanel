package io.craftpanel.master.service.migration

import io.craftpanel.master.domain.MigrationStatus
import io.craftpanel.master.service.MigrationEvent
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds

class MigrationRunner(private val steps: List<MigrationStep>, private val plan: MigrationPlan, private val coord: MigrationCoordinator) {

    suspend fun run() {
        var completed = false
        try {
            for (step in steps) {
                val stepId = coord.startStep(plan, step.stepNumber, step.description)
                when (val result = step.execute(plan, coord)) {
                    is StepResult.Success -> coord.completeStep(stepId, true)

                    is StepResult.Failure -> {
                        coord.completeStep(stepId, false, result.error)
                        coord.failMigration(plan, result.error)
                        return
                    }
                }
                if (step.stepNumber == 4) delay(2.seconds)
            }
            coord.updateStatus(plan, MigrationStatus.COMPLETED)
            coord.emit(MigrationEvent.Completed)
            completed = true
        } finally {
            // A failed migration must not leave the source under the no_restart sync guard —
            // otherwise a future crash would never auto-restart it.
            if (!completed) runCatching { coord.unfreezeSource(plan) }
            runCatching { coord.closeRsyncSession() }
        }
    }
}
