package io.craftpanel.agent.desired

import io.craftpanel.proto.ServerDesiredState
import io.craftpanel.proto.StartContainerCommand
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-server desired state the agent converges towards. Process-scoped singleton:
 * survives agent reconnects (the store outlives the control-stream scope) and dies
 * with the process. Master re-pushes all envelopes on reconnect and on boot, so
 * nothing on disk is required to re-converge.
 */
data class DesiredState(
    val serverId: String,
    val desired: ServerDesiredState.Desired,
    /** Full runtime spec the agent converges to; null until the first push with a spec. */
    val spec: StartContainerCommand?,
    /**
     * Consecutive failed starts/crashes since the container last ran for at least the restart
     * window. Reset to zero by a user (re)start, and back to one by a run long enough to count as
     * stable — never by a start that merely launches the container.
     */
    val restartCount: Int,
    /**
     * Epoch millis of the last start the agent issued for this server; null until the first one.
     * Doubles as the "this is a retry, not a first provision" marker: a container that is absent
     * after an attempt is a failed start and is budget-capped, while a server that was never
     * attempted is provisioning and is not.
     */
    val lastAttemptEpochMillis: Long?,
    /** Run-once: stop-if-running then start. Cleared after application. */
    val forceRestart: Boolean,
    /** Run-once: SIGKILL. Cleared after application. */
    val force: Boolean,
    /** Sticky: suppress crash-restart while desired=RUNNING. */
    val noRestart: Boolean,
    /** Whether to sample this server's JVM heap (per-server; from the envelope). The poll interval
     *  itself is install-wide and read live from [io.craftpanel.agent.config.RuntimeSettingsStore]. */
    val jvmMetricsEnabled: Boolean = true
) {

    companion object {

        fun unset(serverId: String) = DesiredState(
            serverId = serverId,
            desired = ServerDesiredState.Desired.DESIRED_UNSPECIFIED,
            spec = null,
            restartCount = 0,
            lastAttemptEpochMillis = null,
            forceRestart = false,
            force = false,
            noRestart = false
        )
    }
}

/**
 * Thread-safe in-memory store of per-server desired state. Reads/writes are atomic per key; callers
 * that must not observe a half-applied envelope serialize through [ConvergenceLoop]'s per-server
 * lock, which is held around every read-modify-write cycle.
 */
class DesiredStateStore {

    private val states = ConcurrentHashMap<String, DesiredState>()

    /** Applies [mutate] atomically per server; returns the resulting state. */
    fun upsert(serverId: String, mutate: (DesiredState) -> DesiredState): DesiredState {
        val updated = mutate(states.getOrDefault(serverId, DesiredState.unset(serverId)))
        states[serverId] = updated
        return updated
    }

    fun get(serverId: String): DesiredState = states[serverId] ?: DesiredState.unset(serverId)

    /** True when this agent has a desired state for [serverId] — i.e. master assigned it to this node. */
    fun contains(serverId: String): Boolean = states.containsKey(serverId)

    fun all(): List<DesiredState> = states.values.toList()

    /** Removes the server from the store (permanent server deletion). */
    fun remove(serverId: String) {
        states.remove(serverId)
    }
}
