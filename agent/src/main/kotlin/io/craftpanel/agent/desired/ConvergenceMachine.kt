package io.craftpanel.agent.desired

import io.craftpanel.proto.RestartBudget
import io.craftpanel.proto.ServerDesiredState

/**
 * Snapshot of the container's actual on-node state, gathered by the loop's operator layer.
 *
 * [lastRunMillis] is the duration of the most recently *completed* run (Docker
 * `FinishedAt - StartedAt`); null when the container never ran or is currently running. It is what
 * distinguishes a crash loop from an isolated crash: a container that stayed up for the whole
 * restart window is not looping, however many times it has crashed before.
 */
data class ActualState(val containerPresent: Boolean, val running: Boolean, val lastRunMillis: Long? = null)

/** What the agent must do to converge [DesiredState] towards [ActualState]. */
sealed interface ConvergenceDecision {

    /** Already converged — nothing to do. Loop re-affirms the status that reflects reality. */
    data object NoOp : ConvergenceDecision

    /**
     * Bring the container up: remove an existing container first (always recreate), then create and
     * start. A start is never a bare `docker start` of a stale container.
     */
    data object EnsureRunning : ConvergenceDecision

    /** Graceful stop (`docker stop` with the stop command), then STARTING→no-op. */
    data object EnsureStopped : ConvergenceDecision

    /** Immediate SIGKILL (skip the graceful step) — `force=true`. */
    data object ForceKill : ConvergenceDecision

    /** User-initiated restart (force_restart): stop-if-running, then recreate. Never budget-capped. */
    data object ConditionalRestart : ConvergenceDecision

    /** Desired=RUNNING, container is not running, and the crash-restart budget is exhausted. */
    data class CrashLooped(val reason: String) : ConvergenceDecision
}

data class ConvergenceResult(
    val decision: ConvergenceDecision,
    /** The [DesiredState] after this decision — one-shot flags cleared, counts advanced. */
    val next: DesiredState
)

/**
 * Pure next-state function for desired-state convergence. No Docker, no I/O, no clock —
 * [nowMillis] is an explicit input so every output follows deterministically from inputs
 * (trivially table-testable). Uses the master-supplied restart budget semantics:
 *
 * - A start is allowed while the count of *consecutive* failures is `<= max_attempts`. The count is
 *   reset by an explicit user (re)start (handled by [ConvergenceLoop]) and by the container having
 *   kept running for at least the restart window — a run that long proves the failure is not a
 *   loop, so the next crash is treated as a fresh one. It is NOT reset by a start that merely
 *   launches the container: the counter is anchored at the last completed run's duration, not at a
 *   window whose start is frozen in the past. That distinction is what makes a crash loop with
 *   slow crashes (and a second crash loop in the same server's life) detectable at all.
 * - `max_attempts <= 0` means "never auto-restart" — immediate [ConvergenceDecision.CrashLooped].
 * - Provisioning (this agent has never attempted a start) is never budget-capped. A container that
 *   is absent *after* an attempt is a failed start and is budget-capped like a crash, so a
 *   create/pull loop cannot retry forever in silence.
 */
object ConvergenceMachine {

    fun decide(state: DesiredState, actual: ActualState, budget: RestartBudget? = null, nowMillis: Long = System.currentTimeMillis()): ConvergenceResult {
        if (state.desired == ServerDesiredState.Desired.DESIRED_UNSPECIFIED) {
            return ConvergenceResult(ConvergenceDecision.NoOp, state)
        }

        return when (state.desired) {
            ServerDesiredState.Desired.STOPPED -> decideStopped(state, actual)
            ServerDesiredState.Desired.RUNNING -> decideRunning(state, actual, budget, nowMillis)
            else -> ConvergenceResult(ConvergenceDecision.NoOp, state)
        }
    }

    private fun decideStopped(state: DesiredState, actual: ActualState): ConvergenceResult {
        if (!actual.running) {
            // Already stopped (or never created) — converged. One-shot `force` is still cleared.
            return ConvergenceResult(ConvergenceDecision.NoOp, state.clearOneShots())
        }
        return if (state.force) {
            ConvergenceResult(ConvergenceDecision.ForceKill, state.clearOneShots())
        } else {
            ConvergenceResult(ConvergenceDecision.EnsureStopped, state.clearOneShots())
        }
    }

    private fun decideRunning(state: DesiredState, actual: ActualState, budget: RestartBudget?, nowMillis: Long): ConvergenceResult {
        // Already running. A user-initiated restart (force_restart) still fires; everything else
        // is a no-op — a spec change while running is reconfigure-only, applied at next start.
        if (actual.running) {
            return if (state.forceRestart) {
                ConvergenceResult(ConvergenceDecision.ConditionalRestart, state.startAttempt(nowMillis))
            } else {
                ConvergenceResult(ConvergenceDecision.NoOp, state)
            }
        }

        // Not running.
        if (state.forceRestart) {
            // force_restart is only meaningful when we actually run; a stopped server with the
            // flag pending will consume the flag as an ordinary start. A user restart is never
            // budget-capped, but it still counts as an attempt so a failed start is budgeted.
            return ConvergenceResult(ConvergenceDecision.EnsureRunning, state.startAttempt(nowMillis))
        }

        // Provisioning: this agent has never issued a start for the server — first start, never
        // budget-capped. Anything else (container present, or an earlier attempt that left no
        // container behind) is a failure and counts against the budget.
        val attempted = actual.containerPresent || state.lastAttemptEpochMillis != null
        if (!attempted) {
            return ConvergenceResult(ConvergenceDecision.EnsureRunning, state.startAttempt(nowMillis))
        }

        // no_restart suppresses the crash-restart (migration window) — no status, no restart.
        if (state.noRestart) {
            return ConvergenceResult(ConvergenceDecision.NoOp, state)
        }

        val maxAttempts = budget?.maxAttempts
        val allowed = maxAttempts?.let { it > 0 } ?: true
        if (!allowed) {
            return ConvergenceResult(
                ConvergenceDecision.CrashLooped("restart budget max_attempts=$maxAttempts prohibits auto-restart"),
                state
            )
        }

        // A container that stayed up for the whole window is not crash-looping, however many times
        // it has failed before: the failure that just happened starts a fresh run of the budget.
        // Anything shorter (or a start that never produced a run at all) is consecutive.
        val stableRun = actual.lastRunMillis?.let { it >= windowMillis(budget) } ?: false
        val candidateCount = if (stableRun) 1 else state.restartCount + 1
        val limit = maxAttempts ?: Int.MAX_VALUE
        if (candidateCount > limit) {
            return ConvergenceResult(ConvergenceDecision.CrashLooped(crashReason(state, actual, limit, budget)), state)
        }

        val next = state.startAttempt(nowMillis).copy(restartCount = candidateCount)
        return ConvergenceResult(ConvergenceDecision.EnsureRunning, next)
    }

    /** Why the budget ran out — the two failure shapes need different operator responses. */
    private fun crashReason(state: DesiredState, actual: ActualState, limit: Int, budget: RestartBudget?): String {
        val window = budget?.windowSeconds ?: 0
        return if (!actual.containerPresent) {
            "container absent after ${state.restartCount} failed start(s) (max_attempts=$limit)"
        } else {
            val lastRun = actual.lastRunMillis?.let { "${it / 1000}s" } ?: "never ran"
            "crash-restart budget exhausted (${state.restartCount}/$limit consecutive, last run $lastRun, " +
                "stable after ${window}s)"
        }
    }

    /**
     * The restart window as a duration, saturating: `windowSeconds * 1000` overflows for the
     * "no budget" sentinel and would turn into a small negative window.
     */
    private fun windowMillis(budget: RestartBudget?): Long {
        val seconds = budget?.windowSeconds ?: return Long.MAX_VALUE
        if (seconds <= 0) return Long.MAX_VALUE
        return seconds.coerceAtMost(Long.MAX_VALUE / 1000) * 1000
    }

    /** Consumes the one-shot flags and records this converge as a start attempt (budget marker). */
    private fun DesiredState.startAttempt(nowMillis: Long): DesiredState = copy(forceRestart = false, force = false, lastAttemptEpochMillis = nowMillis)

    private fun DesiredState.clearOneShots(): DesiredState = copy(forceRestart = false, force = false)
}
