package io.craftpanel.agent.desired

import io.craftpanel.agent.config.AgentConfig
import io.craftpanel.agent.docker.ContainerManager
import io.craftpanel.agent.docker.ContainerObservation
import io.craftpanel.agent.docker.ContainerUnavailableException
import io.craftpanel.agent.docker.NetworkManager
import io.craftpanel.agent.grpc.handlers.SymlinkMaintainer
import io.craftpanel.agent.grpc.handlers.serverDataRoot
import io.craftpanel.common.ServerPaths
import io.craftpanel.proto.StartContainerCommand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.nio.file.Files

/**
 * Docker-executing half of the convergence machine: turns a [ConvergenceDecision] into docker
 * calls. All container mechanics (create-if-absent / recreate / pull / mount / symlink / start /
 * stop / kill) live here so the loop stays a thin orchestrator.
 *
 * Stop parameters come from the spec's stop_command plus a default timeout (mirror of master's
 * stop default). Observe that this operator must always be entered through a [ConvergenceLoop] so
 * the WatcherGate invariant (authored deaths are never reported as crashes) is preserved — the gate
 * lives inside [ContainerManager].
 */
class ContainerOperator(
    private val containerManager: ContainerManager,
    private val networkManager: NetworkManager,
    private val config: AgentConfig,
    /**
     * Ensures the node's mc-router is present and correct before an exposed server starts, so its
     * `mc-router.host` label routes as soon as the container is up. Injected from
     * [io.craftpanel.agent.docker.RouterSupervisor.ensureReady]; defaults to a no-op so unexposed
     * starts and tests never touch the router.
     */
    private val ensureRouterRunning: suspend () -> Unit = {},
    /** Ensures the node's managed Traefik is ready before starting a server with a Bedrock route. */
    private val ensureTraefikRunning: suspend () -> Unit = {},
    /** Bounded retry budget for a transient host-port conflict at start (see [startWithPortConflictRetry]). */
    private val startConflictMaxAttempts: Int = 12,
    private val startConflictRetryDelayMs: Long = 5_000L
) {

    private val log = LoggerFactory.getLogger(ContainerOperator::class.java)

    /** Observe the live container's state: present snapshot, absent, or daemon unavailable. */
    fun observe(containerName: String): ContainerObservation = containerManager.observeContainer(containerName)

    /** Server ids whose container is currently running — one Docker call, for the reconcile sweep. */
    suspend fun runningServerIds(): Set<String> = withContext(Dispatchers.IO) {
        containerManager.listRunningContainerIds().map { it.first }.toSet()
    }

    /**
     * Brings the container to running against [spec]. The container is always recreated: an
     * existing one is removed first, then a fresh one is created from [spec] and started. This
     * guarantees the live container always reflects the stored spec (env, mounts, ports, …) at
     * every start, so there is no recreate-if-diff decision to get wrong. Throws on failure so the
     * caller reports UNHEALTHY / retries.
     */
    suspend fun ensureRunning(spec: StartContainerCommand) {
        val containerName = spec.containerName
        val dataDir = ServerPaths.dataDir(config.hostDataBasePath, spec.serverId, spec.dataDirName)
        val observation = withContext(Dispatchers.IO) { containerManager.observeContainer(containerName) }
        if (observation is ContainerObservation.Unavailable) {
            throw ContainerUnavailableException(observation.reason, observation.cause)
        }
        val exists = observation is ContainerObservation.Present
        log.info("Converge: recreate container $containerName (exists=$exists)")
        // Only servers carrying an mc-router routing label need the router. Block on it first so the
        // label routes the moment the container is up instead of waiting for the next supervisor tick.
        if (spec.publicHostname.isNotEmpty()) {
            withContext(Dispatchers.IO) { ensureRouterRunning() }
        }
        if (spec.publicHostname.isNotEmpty() && spec.bedrockSignallingPort > 0) {
            withContext(Dispatchers.IO) { ensureTraefikRunning() }
        }
        if (exists) {
            withContext(Dispatchers.IO) { containerManager.removeContainer(containerName, force = true) }
        }
        withContext(Dispatchers.IO) { containerManager.pullImage(spec.image) }
        val specWithMount = spec.toBuilder()
            .addMounts(
                io.craftpanel.proto.volumeMount {
                    hostPath = dataDir
                    containerPath = spec.dataContainerPath.ifEmpty { "/data" }
                    readOnly = false
                }
            )
            .build()
        val dockerNetwork = spec.dockerNetwork
        if (dockerNetwork.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                networkManager.ensureNetwork(dockerNetwork)
                // Attach mc-router and traefik to the network before the container exists, so the
                // routing labels are reachable the moment the container is up.
                networkManager.attachToNetwork(dockerNetwork)
                networkManager.attachTraefikToNetwork(dockerNetwork)
            }
        }
        withContext(Dispatchers.IO) { containerManager.createContainer(specWithMount) }
        runCatching {
            val canonicalRoot = serverDataRoot(config.dataBasePath, spec.serverId)
            Files.createDirectories(canonicalRoot)
            SymlinkMaintainer.createServerNameSymlink(
                serversByNameRoot = config.serversByNameRoot,
                name = spec.serverName,
                canonicalPath = canonicalRoot
            )
        }.onFailure { log.warn("Failed to create servers-by-name symlink for ${spec.serverId}", it) }
        withContext(Dispatchers.IO) { startWithPortConflictRetry(containerName) }
    }

    /**
     * Starts the container, retrying while Docker reports its host port is still bound. Deleting a
     * server frees its port in master's registry immediately, but the agent may not have finished
     * removing the old container yet — so a freshly created server can be handed a port that is
     * briefly still in use. The conflict clears once the old container is gone, so a bounded retry
     * rides it out instead of leaving the new server permanently UNHEALTHY.
     */
    private suspend fun startWithPortConflictRetry(containerName: String) {
        var attempt = 1
        while (true) {
            val failure = runCatching { containerManager.startContainer(containerName) }.exceptionOrNull()
                ?: return
            if (!failure.isHostPortConflict() || attempt >= startConflictMaxAttempts) throw failure
            log.warn(
                "Start of {} failed — host port still in use ({}); retry {}/{} in {}ms",
                containerName,
                failure.message,
                attempt,
                startConflictMaxAttempts,
                startConflictRetryDelayMs
            )
            delay(startConflictRetryDelayMs)
            attempt++
        }
    }

    private fun Throwable.isHostPortConflict(): Boolean {
        val text = message?.lowercase() ?: return false
        return "address already in use" in text ||
            "port is already allocated" in text ||
            "failed to bind host port" in text
    }

    /** Graceful stop (signal/stdin stop command then Docker stop with [timeoutSeconds] timeout). */
    suspend fun ensureStopped(containerName: String, timeoutSeconds: Int = ContainerManager.DEFAULT_STOP_TIMEOUT_SECONDS, stopCommand: String = "") {
        withContext(Dispatchers.IO) { containerManager.stopContainer(containerName, timeoutSeconds, stopCommand) }
    }

    /** Immediate SIGKILL. */
    suspend fun forceKill(containerName: String) {
        withContext(Dispatchers.IO) { containerManager.killContainer(containerName) }
    }
}
