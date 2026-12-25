package io.craftpanel.agent.docker

import com.github.dockerjava.api.async.ResultCallback
import com.github.dockerjava.api.model.Frame
import io.craftpanel.proto.ContainerState
import io.craftpanel.proto.StartContainerCommand
import java.io.InputStream

/**
 * A read-only view of a container's actual on-node state, reconstructed from `docker inspect`.
 * The desired-state layer needs presence, run state, and — for crash-loop detection — how long the
 * last completed run lasted: every start recreates, so the live container's configuration never
 * needs comparing against the spec.
 */
data class ContainerSnapshot(
    /** Whether the container is currently running (`State.Running`). */
    val running: Boolean = false,
    /**
     * Duration of the most recently completed run (`FinishedAt - StartedAt`), or null when the
     * container has never run or is still running. Docker keeps both timestamps for an exited
     * container, so this survives the crash itself.
     */
    val lastRunMillis: Long? = null
)

/**
 * Outcome of observing a managed container in Docker. Distinguishes a container that genuinely
 * does not exist from a Docker daemon that could not answer — the convergence decision must skip
 * (not treat as absent and recreate) on a daemon/transport failure.
 */
sealed interface ContainerObservation {

    /** Docker confirmed the container does not exist. */
    data object Absent : ContainerObservation

    /** Docker answered with the container's live snapshot. */
    data class Present(val snapshot: ContainerSnapshot) : ContainerObservation

    /** Docker could not answer (daemon/transport failure); [cause] carries the original error. */
    data class Unavailable(val reason: String, val cause: Throwable? = null) : ContainerObservation
}

/** Thrown when Docker cannot be observed while a converge requires the container's state. */
class ContainerUnavailableException(reason: String, cause: Throwable? = null) : RuntimeException("Container daemon unavailable: $reason", cause)

/**
 * Minimal identity of a running managed container, taken from a single Docker list call.
 */
data class RunningContainer(val serverId: String, val containerId: String)

/**
 * Container operations against the node's Docker daemon, with death-gating built in:
 * stop/kill/remove mark the resulting death intentional and start registers ownership,
 * so the [ContainerEventWatcher] never reports a death this agent caused.
 */
interface ContainerManager {

    fun listRunningContainers(): List<RunningContainer>

    /** Convenience projection for callers that only need the server/container identity. */
    fun listRunningContainerIds(): List<Pair<String, String>> = listRunningContainers().map { it.serverId to it.containerId }

    fun listContainers(): List<ContainerState>

    fun createContainer(cmd: StartContainerCommand): String

    /**
     * Observes the container's actual state. Only a `NotFoundException` from Docker means
     * [ContainerObservation.Absent]; any transport/daemon failure is
     * [ContainerObservation.Unavailable] so convergence skips instead of recreating.
     */
    fun observeContainer(containerName: String): ContainerObservation

    /**
     * Ensures [image] is available locally, pulling it when the recorded copy is missing or older
     * than the configured max age.
     *
     * A failed pull is not fatal while a local copy exists — that copy is used. It throws
     * [IllegalStateException] only when the image is absent and every attempt failed, so callers
     * report the real reason instead of a later `No such image` from container creation.
     */
    fun pullImage(image: String)

    /**
     * Best-effort pre-pull of [image] (unconditional; Docker no-ops when the tag has not moved).
     * Distinct from [pullImage]: a refresh never fails the caller, it only logs.
     */
    fun refreshImage(image: String)

    fun startContainer(containerName: String)

    fun stopContainer(containerName: String, timeoutSeconds: Int, stopCommand: String)

    fun killContainer(containerName: String)

    fun removeContainer(containerName: String, force: Boolean)

    fun getContainerNetworkNames(containerName: String): List<String>

    fun getContainerId(containerName: String): String?

    fun execRconCommand(serverId: String, command: String)

    fun isSwarmActive(): Boolean

    fun attachInteractive(containerName: String, inputStream: InputStream, callback: ResultCallback<Frame>): ResultCallback<Frame>

    fun fetchLogs(containerName: String, tailLines: Int, callback: ResultCallback<Frame>): ResultCallback<Frame>

    fun shutdownAll(timeoutSeconds: Int): Pair<Int, Int>

    companion object {
        /** Default graceful-stop timeout, mirrored from master's `ContainerLifecycle.stopTimeout`. */
        const val DEFAULT_STOP_TIMEOUT_SECONDS = 45
    }
}
