package io.craftpanel.agent.desired

import io.craftpanel.proto.RestartBudget
import io.craftpanel.proto.ServerDesiredState
import io.craftpanel.proto.StartContainerCommand
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class ConvergenceMachineTest :
    FunSpec({

        val now = 1_000_000_000_000L

        fun restartBudget(maxAttempts: Int = 3, windowSeconds: Long = 600) = RestartBudget.newBuilder()
            .setMaxAttempts(maxAttempts)
            .setWindowSeconds(windowSeconds)
            .build()

        val baseSpec = StartContainerCommand.getDefaultInstance()

        fun state(
            desired: ServerDesiredState.Desired = ServerDesiredState.Desired.RUNNING,
            restartCount: Int = 0,
            lastAttemptEpochMillis: Long? = null,
            forceRestart: Boolean = false,
            force: Boolean = false,
            noRestart: Boolean = false,
            spec: StartContainerCommand? = baseSpec
        ) = DesiredState(
            serverId = "srv-1",
            desired = desired,
            spec = spec,
            restartCount = restartCount,
            lastAttemptEpochMillis = lastAttemptEpochMillis,
            forceRestart = forceRestart,
            force = force,
            noRestart = noRestart
        )

        // The budget is an install-wide input to decide() now, not per-server state; default it here
        // so the table tests read as before.
        fun decide(state: DesiredState, actual: ActualState, nowMillis: Long = now, budget: RestartBudget? = restartBudget()) = ConvergenceMachine.decide(state, actual, budget, nowMillis)

        val running = ActualState(containerPresent = true, running = true)
        val stopped = ActualState(containerPresent = true, running = false, lastRunMillis = 0)
        val absent = ActualState(containerPresent = false, running = false)

        /** An exited container that ran for [millis] before it died. */
        fun ranFor(millis: Long) = ActualState(containerPresent = true, running = false, lastRunMillis = millis)

        test("desired=UNSPECIFIED is always NoOp") {
            val result = decide(
                state(desired = ServerDesiredState.Desired.DESIRED_UNSPECIFIED),
                absent,
                now
            )
            result.decision shouldBe ConvergenceDecision.NoOp
        }

        test("desired=STOPPED already stopped clears one-shots and does nothing") {
            val result = decide(state(desired = ServerDesiredState.Desired.STOPPED, force = true), stopped, now)
            result.decision shouldBe ConvergenceDecision.NoOp
            result.next.force shouldBe false
        }

        test("desired=STOPPED running with force=false issues graceful EnsureStopped") {
            val result = decide(state(desired = ServerDesiredState.Desired.STOPPED), running, now)
            result.decision shouldBe ConvergenceDecision.EnsureStopped
        }

        test("desired=STOPPED running with force=true issues ForceKill") {
            val result = decide(state(desired = ServerDesiredState.Desired.STOPPED, force = true), running, now)
            result.decision shouldBe ConvergenceDecision.ForceKill
            result.next.force shouldBe false
        }

        test("desired=RUNNING and running is a NoOp (spec reconfig applies at next start)") {
            val result = decide(state(), running, now)
            result.decision shouldBe ConvergenceDecision.NoOp
        }

        test("desired=RUNNING and running with force_restart issues ConditionalRestart") {
            val result = decide(state(forceRestart = true), running, now)
            result.decision shouldBe ConvergenceDecision.ConditionalRestart
            result.next.forceRestart shouldBe false
        }

        test("desired=RUNNING, stopped, force_restart pending consumes as an ordinary start") {
            val result = decide(state(forceRestart = true), stopped, now)
            result.decision shouldBe ConvergenceDecision.EnsureRunning
            result.next.forceRestart shouldBe false
        }

        test("a user restart records the start attempt so a failed start is budgeted") {
            val result = decide(state(forceRestart = true), absent, now)
            result.decision shouldBe ConvergenceDecision.EnsureRunning
            result.next.forceRestart shouldBe false
            result.next.lastAttemptEpochMillis shouldBe now
        }

        test("desired=RUNNING with container absent and no prior attempt is provisioning — never budget-capped") {
            val exhausted = state(restartCount = 10)
            val result = decide(exhausted, absent, now)
            result.decision shouldBe ConvergenceDecision.EnsureRunning
            result.next.lastAttemptEpochMillis shouldBe now
        }

        test("container absent after a prior attempt counts as a failed start and is budget-capped") {
            val s = state(restartCount = 3, lastAttemptEpochMillis = now - 1)
            val result = decide(s, absent, now)
            (result.decision as ConvergenceDecision.CrashLooped).reason.contains("absent") shouldBe true
            result.next shouldBe s
        }

        test("first crash within budget issues EnsureRunning and advances the counter") {
            val result = decide(state(), stopped, now)
            result.decision shouldBe ConvergenceDecision.EnsureRunning
            result.next.restartCount shouldBe 1
            result.next.lastAttemptEpochMillis shouldBe now
        }

        test("consecutive crashes accumulate while each run is shorter than the window") {
            val s = state(restartCount = 2, lastAttemptEpochMillis = now - 60_000)
            val result = decide(s, ranFor(30_000), now)
            result.next.restartCount shouldBe 3
        }

        test("a run at least restart_window_seconds long resets the counter — it is not a loop") {
            // The incident this fixes: a single crash-recovered container used to freeze the
            // counter, so a later crash loop was never detected. A stable run now clears it.
            val s = state(restartCount = 2, lastAttemptEpochMillis = now - 60_000)
            val result = decide(s, ranFor(600 * 1000), now)
            result.decision shouldBe ConvergenceDecision.EnsureRunning
            result.next.restartCount shouldBe 1
        }

        test("a run one millisecond short of the window is still consecutive") {
            val s = state(restartCount = 2, lastAttemptEpochMillis = now - 60_000)
            decide(s, ranFor(600 * 1000 - 1), now).next.restartCount shouldBe 3
        }

        test("a long-dead container stops resetting the counter once the budget is exhausted") {
            // Uptime is measured from FinishedAt, not from "now": a container that has been dead
            // for hours is not a long stable run, so the sweep cannot revive the counter.
            val s = state(restartCount = 3, lastAttemptEpochMillis = now - 1)
            (decide(s, stopped, now).decision as ConvergenceDecision.CrashLooped).reason
                .contains("budget exhausted") shouldBe true
        }

        test("exceeding max_attempts reports CrashLooped without advancing") {
            val s = state(restartCount = 3, lastAttemptEpochMillis = now - 1)
            val result = decide(s, stopped, now)
            (result.decision as ConvergenceDecision.CrashLooped).reason.isNotEmpty() shouldBe true
            result.next shouldBe s
        }

        test("max_attempts <= 0 means never auto-restart — immediate CrashLooped") {
            val result = decide(state(), stopped, now, restartBudget(maxAttempts = 0))
            (result.decision as ConvergenceDecision.CrashLooped).reason.isNotEmpty() shouldBe true
        }

        test("no budget means unlimited restarts (no cap)") {
            val result = decide(
                state(restartCount = 9, lastAttemptEpochMillis = now - 1),
                stopped,
                now,
                null
            )
            result.decision shouldBe ConvergenceDecision.EnsureRunning
        }

        test("no_restart suppresses the crash-restart while desired stays RUNNING") {
            val result = decide(state(noRestart = true), stopped, now)
            result.decision shouldBe ConvergenceDecision.NoOp
        }

        // ── always-recreate ────────────────────────────────────────────────────

        test("every start decision recreates (EnsureRunning carries no recreate flag)") {
            // Provisioning, crash-restart and forced start all converge to the same recreate action.
            decide(state(), absent, now).decision shouldBe ConvergenceDecision.EnsureRunning
            decide(state(), stopped, now).decision shouldBe ConvergenceDecision.EnsureRunning
            decide(state(forceRestart = true), stopped, now).decision shouldBe ConvergenceDecision.EnsureRunning
        }

        test("running + force_restart always recreates via ConditionalRestart") {
            decide(state(forceRestart = true), running, now).decision shouldBe ConvergenceDecision.ConditionalRestart
        }

        test("running without force_restart is a NoOp regardless of spec") {
            decide(state(), running, now).decision shouldBe ConvergenceDecision.NoOp
        }
    })
