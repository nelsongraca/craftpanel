package io.craftpanel.agent.docker

import com.github.dockerjava.api.DockerClient
import com.github.dockerjava.api.async.ResultCallback
import com.github.dockerjava.api.exception.ConflictException
import com.github.dockerjava.api.exception.NotFoundException
import com.github.dockerjava.api.model.*
import io.craftpanel.common.ContainerNames
import io.craftpanel.common.DockerLabels
import io.craftpanel.common.PortProtocols
import io.craftpanel.proto.*
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * Docker-backed [ContainerManager]. Owns the death-gating invariant: every stop/kill/remove
 * marks the death intentional on the [WatcherGate] before the docker call, and every successful
 * start registers ownership — so a death this agent caused is never reported as a crash.
 *
 * Server ids are derived from container names: managed containers are always named
 * `$containerNamePrefix-$serverId` (master builds every command's containerName that way, and
 * [execRconCommand] already relied on the same convention).
 */
class DockerContainerManager(
    private val docker: DockerClient,
    private val gate: WatcherGate,
    private val containerNamePrefix: String = ContainerNames.DEFAULT_PREFIX,
    private val pullMaxImageAgeHours: Long = 24,
    private val pullTimes: ImagePullTimes = ImagePullTimes(file = null),
    private val pullRetryDelayMs: Long = PULL_RETRY_DELAY_MS
) : ContainerManager {

    private val log = LoggerFactory.getLogger(DockerContainerManager::class.java)

    private val names = ContainerNames(containerNamePrefix)

    private fun serverIdOf(containerName: String): String = names.serverIdOf(containerName)

    override fun listRunningContainers(): List<RunningContainer> {
        return docker.listContainersCmd()
            .withShowAll(false)
            .exec()
            // Own containers only: the label alone would also match another agent's containers when
            // two agents share a Docker daemon (as the multi-node system tests do), which would make
            // this agent emit duplicate metrics — and, for JVM metrics, sample a server whose
            // per-server toggle was addressed to the other node.
            .filter { it.names.any { n -> names.isManagedContainerName(n.trimStart('/')) } }
            .filter { it.labels.containsKey("craftpanel.server.id") }
            .mapNotNull { container ->
                val serverId = container.labels["craftpanel.server.id"]?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                RunningContainer(
                    serverId = serverId,
                    containerId = container.id
                )
            }
    }

    override fun listContainers(): List<ContainerState> = docker.listContainersCmd()
        .withShowAll(true)
        .exec()
        .filter { it.names.any { n -> names.isManagedContainerName(n.trimStart('/')) } }
        .map { container ->
            containerState {
                containerId = container.id
                containerName = container.names.firstOrNull()
                    ?.trimStart('/') ?: container.id
                serverId = container.labels["craftpanel.server.id"] ?: ""
                runState = when (container.state) {
                    "running" -> ContainerState.RunState.RUNNING
                    "exited" if container.status.contains("(0)") -> ContainerState.RunState.STOPPED
                    else -> ContainerState.RunState.EXITED
                }
            }
        }

    override fun createContainer(cmd: StartContainerCommand): String {
        val exposedPortsList = mutableListOf<ExposedPort>()
        val portBindings = Ports()

        // A "BOTH" mapping publishes the same host port on two sockets; Docker keys bindings by
        // transport, so tcp(p) and udp(p) coexist without a conflict.
        val tcpListenPort = ExposedPort.tcp(cmd.internalListenPort).takeIf { PortProtocols.hasTcp(cmd.containerProtocol) }
        val udpListenPort = ExposedPort.udp(cmd.internalListenPort).takeIf { PortProtocols.hasUdp(cmd.containerProtocol) }
        listOfNotNull(tcpListenPort, udpListenPort).forEach { exposed ->
            exposedPortsList.add(exposed)
            if (cmd.hostPort > 0) {
                portBindings.bind(exposed, Ports.Binding.bindPort(cmd.hostPort))
            }
        }

        cmd.extraPortsList.forEach { extra ->
            val tcpPort = ExposedPort.tcp(extra.containerPort).takeIf { PortProtocols.hasTcp(extra.protocol) }
            val udpPort = ExposedPort.udp(extra.containerPort).takeIf { PortProtocols.hasUdp(extra.protocol) }
            listOfNotNull(tcpPort, udpPort).forEach { exposed ->
                exposedPortsList.add(exposed)
                if (extra.hostPort > 0) {
                    portBindings.bind(exposed, Ports.Binding.bindPort(extra.hostPort))
                }
            }
        }

        val binds = cmd.mountsList.map { mount ->
            Bind(mount.hostPath, Volume(mount.containerPath), if (mount.readOnly) AccessMode.ro else AccessMode.rw)
        }

        val envList = cmd.envVarsMap.map { (k, v) -> "$k=$v" }

        val hostConfig = HostConfig.newHostConfig()
            .withPortBindings(portBindings)
            .withBinds(binds)
            // Restart is app-owned (master decides); Docker must not auto-restart managed containers.
            .withRestartPolicy(RestartPolicy.noRestart())
            .let { cfg ->
                if (cmd.memoryMb > 0) cfg.withMemory(cmd.memoryMb.toLong() * 1024 * 1024) else cfg
            }
            .let { cfg ->
                // Hard CPU cap: millicores → docker --cpus (nanocpus = millicores * 1e6).
                if (cmd.cpuLimitMillicores > 0) cfg.withNanoCPUs(cmd.cpuLimitMillicores.toLong() * 1_000_000L) else cfg
            }
            .let { cfg ->
                if (cmd.dockerNetwork.isNotEmpty()) cfg.withNetworkMode(cmd.dockerNetwork) else cfg
            }

        val response = docker.createContainerCmd(cmd.image)
            .withName(cmd.containerName)
            .withEnv(envList)
            .withExposedPorts(exposedPortsList)
            .withHostConfig(hostConfig)
            .withLabels(
                buildMap {
                    put(DockerLabels.MANAGED, DockerLabels.MANAGED_VALUE)
                    put("craftpanel.server.id", cmd.serverId)
                    if (cmd.publicHostname.isNotEmpty() && PortProtocols.hasTcp(cmd.containerProtocol)) {
                        // mc-router auto-discovery labels (https://github.com/itzg/mc-router).
                        // `mc-router.host` is the routing hostname; `mc-router.port` is the
                        // container-internal Minecraft port; `mc-router.network` tells mc-router
                        // which Docker network to dial the backend on (the container's own server
                        // network, which mc-router is attached to). mc-router is TCP-only, so a
                        // UDP-only backend is skipped; a BOTH mapping is still routable over TCP.
                        put("mc-router.host", cmd.publicHostname)
                        put("mc-router.port", cmd.internalListenPort.toString())
                        if (cmd.dockerNetwork.isNotEmpty()) {
                            put("mc-router.network", cmd.dockerNetwork)
                        }
                    }
                    if (cmd.bedrockSignallingPort > 0) {
                        putAll(
                            traefikLabels(
                                serverId = cmd.serverId,
                                publicHostname = cmd.publicHostname,
                                signallingPort = cmd.bedrockSignallingPort,
                                dockerNetwork = cmd.dockerNetwork
                            )
                        )
                    }
                    if (cmd.stopCommand.isNotEmpty()) {
                        put("craftpanel.stop.command", cmd.stopCommand)
                    }
                }
            )
            .withStdinOpen(true)
            .let { createCmd ->
                // The server name is the container hostname, so it resolves as a DNS name on the
                // shared network (Docker folds Config.Hostname into the endpoint's DNS names).
                if (cmd.serverName.isNotEmpty()) createCmd.withHostName(cmd.serverName) else createCmd
            }
            .let { createCmd ->
                if (cmd.containerUser.isNotEmpty()) createCmd.withUser(cmd.containerUser) else createCmd
            }
            .exec()

        log.info("Created container ${cmd.containerName} (server ${cmd.serverId})")
        return response.id
    }

    override fun observeContainer(containerName: String): ContainerObservation = try {
        val info = docker.inspectContainerCmd(containerName)
            .exec()
        val state = info.state
        ContainerObservation.Present(
            ContainerSnapshot(
                running = state?.running ?: false,
                lastRunMillis = completedRunMillis(
                    startedAt = dockerEpochMillis(state?.startedAt),
                    finishedAt = dockerEpochMillis(state?.finishedAt)
                )
            )
        )
    } catch (_: NotFoundException) {
        ContainerObservation.Absent
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        ContainerObservation.Unavailable(e.message ?: "interrupted", e)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ContainerObservation.Unavailable(e.message ?: e.javaClass.simpleName, e)
    }

    override fun pullImage(image: String) = pullImage(image, pullMaxImageAgeHours)

    override fun refreshImage(image: String) {
        val ref = withDefaultTag(image)
        runCatching { docker.pullImageWithRetry(ref, pullRetryDelayMs) }
            .onSuccess {
                pullTimes.record(ref)
                log.info("Refreshed image $ref")
            }
            .onFailure {
                log.warn("Failed to refresh image $ref — keeping local copy: ${it.message}")
            }
    }

    private fun pullImage(image: String, maxAgeHours: Long) {
        // Docker's pull API does not default the tag — see [withDefaultTag].
        val ref = withDefaultTag(image)
        val present = imagePresent(ref)
        val age = pullTimes.age(ref)

        if (present && age != null && age.toHours() < maxAgeHours) {
            log.info("Skipping pull for $ref — local copy pulled ${age.toMinutes()}m ago (max ${maxAgeHours}h)")
            return
        }
        if (present) {
            val freshness = age?.let { "is ${it.toHours()}h old" } ?: "has no recorded pull time"
            log.info("Local copy of $ref $freshness — pulling a fresh one")
        }

        try {
            docker.pullImageWithRetry(ref, pullRetryDelayMs)
        } catch (ex: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ex
        } catch (ex: Exception) {
            if (present) {
                // A stale cached copy is better than refusing to start: the caller can still run.
                log.warn("Failed to pull image $ref — using the local copy already on this node: ${ex.message}")
                return
            }
            throw IllegalStateException(
                "Image $ref is not available on this node: $PULL_ATTEMPTS pull attempts failed (${ex.message}). " +
                    "Check the node's registry mirror/proxy configuration.",
                ex
            )
        }
        pullTimes.record(ref)
        log.info("Pulled image $ref")
    }

    /** Whether a local copy exists at all — `inspectImageCmd` throws [NotFoundException] when absent. */
    private fun imagePresent(ref: String): Boolean = runCatching {
        docker.inspectImageCmd(ref)
            .exec()
        true
    }.getOrDefault(false)

    override fun startContainer(containerName: String) {
        docker.startContainerCmd(containerName)
            .exec()
        log.info("Started container $containerName")
        gate.markStarted(serverIdOf(containerName))
    }

    override fun stopContainer(containerName: String, timeoutSeconds: Int, stopCommand: String) {
        gate.markStopping(serverIdOf(containerName))
        val timeout = timeoutSeconds.takeIf { it > 0 } ?: ContainerManager.DEFAULT_STOP_TIMEOUT_SECONDS

        when (val action = parseStopAction(stopCommand)) {
            is StopAction.Signal -> {
                val exited = sendSignalToContainer(containerName, action.signal, timeout)
                if (exited) {
                    log.info("Container {} exited cleanly after signal {}", containerName, action.signal)
                    return
                }
                log.warn("Container {} did not exit within {}s after signal {} — force stopping", containerName, timeout, action.signal)
            }

            StopAction.WriteText -> {
                val exited = sendStopCommandToStdin(containerName, stopCommand, timeout)
                if (exited) {
                    log.info("Container {} exited cleanly after stop command", containerName)
                    return
                }
                log.warn("Container {} did not exit within {}s after stop command — force stopping", containerName, timeout)
            }

            // Empty stop command — proceed directly to Docker stop.
            StopAction.Skip -> {}
        }

        try {
            docker.stopContainerCmd(containerName)
                .withTimeout(if (stopCommand.isNotEmpty()) 5 else timeout)
                .exec()
            log.info("Stopped container {}", containerName)
        } catch (_: NotFoundException) {
            // Container already gone (e.g. server was never started) — stopping is
            // idempotent, the desired end state (not running) already holds.
            log.info("Container {} does not exist — treating stop as already-stopped", containerName)
        }
    }

    private fun sendStopCommandToStdin(containerName: String, command: String, timeoutSeconds: Int): Boolean = runCatching {
        val inputStream = ByteArrayInputStream("$command\n".toByteArray())

        docker.attachContainerCmd(containerName)
            .withStdIn(inputStream)
            .withStdOut(true)
            .withStdErr(true)
            .withFollowStream(true)
            .withLogs(true)
            .exec(ResultCallback.Adapter())
            .awaitCompletion(timeoutSeconds.toLong(), TimeUnit.SECONDS)

        docker.inspectContainerCmd(containerName)
            .exec().state?.running != true
    }.getOrElse { e ->
        log.warn("Failed to send stop command to container {}: {}", containerName, e.message)
        false
    }

    /**
     * Sends a Unix signal to the container's main process (PID 1) — the same signal a
     * terminal Ctrl+C (SIGINT) would deliver. Best-effort: whether the image's entrypoint
     * forwards the signal to the server process is the same contract `docker stop`
     * (SIGTERM) already relies on.
     */
    private fun sendSignalToContainer(containerName: String, signal: String, timeoutSeconds: Int): Boolean = runCatching {
        docker.killContainerCmd(containerName)
            .withSignal(signal)
            .exec()
        waitForExit(containerName, timeoutSeconds)
    }.getOrElse { e ->
        log.warn("Failed to send signal {} to container {}: {}", signal, containerName, e.message)
        false
    }

    /** Polls container state until it exits (or inspect fails), up to [timeoutSeconds]. */
    private fun waitForExit(containerName: String, timeoutSeconds: Int): Boolean {
        val timeoutNanos = TimeUnit.SECONDS.toNanos(timeoutSeconds.toLong())
        val deadline = System.nanoTime() + timeoutNanos
        while (System.nanoTime() < deadline) {
            val running = runCatching {
                docker.inspectContainerCmd(containerName)
                    .exec().state?.running ?: false
            }.getOrDefault(false)
            if (!running) return true
            Thread.sleep(500)
        }
        return false
    }

    override fun killContainer(containerName: String) {
        gate.markStopping(serverIdOf(containerName))
        try {
            docker.killContainerCmd(containerName)
                .exec()
            log.info("Force-killed container {}", containerName)
        } catch (_: NotFoundException) {
            // Container already gone — force-kill is idempotent.
            log.info("Container {} does not exist — treating force-kill as already-stopped", containerName)
        } catch (_: ConflictException) {
            // Container exists but is not running — desired state already achieved.
            log.info("Container {} is not running — treating force-kill as already-stopped", containerName)
        }
    }

    override fun removeContainer(containerName: String, force: Boolean) {
        gate.markStopping(serverIdOf(containerName))
        try {
            docker.removeContainerCmd(containerName)
                .withForce(force)
                .exec()
            log.info("Removed container $containerName")
        } catch (_: NotFoundException) {
            // Container already gone — removal is idempotent.
            log.info("Container {} does not exist — treating remove as already-removed", containerName)
        }
        gate.markRemoved(serverIdOf(containerName))
    }

    override fun getContainerNetworkNames(containerName: String): List<String> = runCatching {
        docker.inspectContainerCmd(containerName)
            .exec()
            .networkSettings?.networks?.keys?.toList() ?: emptyList()
    }.getOrDefault(emptyList())

    override fun getContainerId(containerName: String): String? = runCatching {
        docker.inspectContainerCmd(containerName)
            .exec().id
    }.getOrNull()

    override fun execRconCommand(serverId: String, command: String) {
        val containerName = names.container(serverId)
        runCatching {
            val exec = docker.execCreateCmd(containerName)
                .withCmd("rcon-cli", command)
                .withAttachStdout(false)
                .withAttachStderr(false)
                .exec()
            docker.execStartCmd(exec.id)
                .withDetach(true)
                .exec(ResultCallback.Adapter())
        }.onFailure { log.warn("RCON exec failed for server $serverId: command='$command'", it) }
    }

    override fun isSwarmActive(): Boolean = runCatching {
        docker.infoCmd()
            .exec().swarm?.localNodeState?.name?.lowercase() == "active"
    }.getOrDefault(false)

    override fun attachInteractive(containerName: String, inputStream: InputStream, callback: ResultCallback<Frame>): ResultCallback<Frame> = docker.attachContainerCmd(containerName)
        .withStdIn(inputStream)
        .withStdOut(true)
        .withStdErr(true)
        .withFollowStream(true)
        .withLogs(false)
        .exec(callback)

    override fun fetchLogs(containerName: String, tailLines: Int, callback: ResultCallback<Frame>): ResultCallback<Frame> = docker.logContainerCmd(containerName)
        .withTail(tailLines)
        .withStdOut(true)
        .withStdErr(true)
        .withFollowStream(false)
        .exec(callback)

    override fun shutdownAll(timeoutSeconds: Int): Pair<Int, Int> {
        val containers = docker.listContainersCmd()
            .withShowAll(false)
            .exec()
            .filter { it.labels.containsKey(DockerLabels.MANAGED) }

        // Mark all as stopping first — prevents watcher from reporting unexpected deaths
        for (container in containers) {
            val serverId = container.labels["craftpanel.server.id"]
            if (serverId != null) gate.markStopping(serverId)
        }

        var graceful = 0
        var forced = 0

        for (container in containers) {
            val name = container.names.firstOrNull()
                ?.trimStart('/') ?: container.id
            val stopCommand = container.labels["craftpanel.stop.command"] ?: ""

            runCatching {
                stopContainer(name, timeoutSeconds, stopCommand)
                graceful++
            }.onFailure {
                log.warn("Graceful stop failed for $name — force stopping", it)
                runCatching {
                    docker.killContainerCmd(container.id)
                        .exec()
                }
                forced++
            }
        }

        return Pair(graceful, forced)
    }
}

/** How to interpret a configured stop command when stopping a container. */
private sealed interface StopAction {

    /** Empty stop command — skip any stdin/signal step, Docker stop directly. */
    data object Skip : StopAction

    /** The container's main process receives this Unix signal (e.g. SIGINT). */
    data class Signal(val signal: String) : StopAction

    /** The command is written verbatim to container stdin. */
    data object WriteText : StopAction
}

/**
 * Sentinel stop commands that deliver a Unix signal instead of text to stdin:
 *
 * | value     | signal    | meaning                                        |
 * |-----------|-----------|------------------------------------------------|
 * | `^C`      | SIGINT    | terminal Ctrl+C                                |
 * | `^\`      | SIGQUIT   | terminal Ctrl+\ (thread dump / core dump)      |
 * | `SIG*`    | as-named  | any explicit signal name (SIGTERM, SIGHUP, …)  |
 *
 * Anything else is treated as a text stop command; empty skips stdin entirely.
 */
private fun parseStopAction(command: String): StopAction = when {
    command.isEmpty() -> StopAction.Skip
    command == "^C" -> StopAction.Signal("SIGINT")
    command == "^\\" -> StopAction.Signal("SIGQUIT")
    command.matches(SIGNAL_NAME_REGEX) -> StopAction.Signal(command)
    else -> StopAction.WriteText
}

private val SIGNAL_NAME_REGEX = Regex("SIG[A-Z0-9]+")

/**
 * Docker renders an unset timestamp as the zero time (`0001-01-01T00:00:00Z`), which is not a real
 * instant we can measure a run against. Anything before this floor is treated as absent.
 */
private val MIN_REAL_DOCKER_MILLIS = Instant.parse("2000-01-01T00:00:00Z").toEpochMilli()

/** Parses a Docker RFC3339-nano timestamp, returning null for blank/invalid/zero-time values. */
private fun dockerEpochMillis(raw: String?): Long? = raw
    ?.takeIf { it.isNotBlank() }
    ?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
    ?.takeIf { it >= MIN_REAL_DOCKER_MILLIS }

/**
 * Duration of the container's most recent completed run. Null while it is still running (Docker
 * reports a zero `FinishedAt`) or when it never started — the crash-loop budget must not read a
 * container that has been *dead* for a long time as a long stable run.
 */
private fun completedRunMillis(startedAt: Long?, finishedAt: Long?): Long? = when {
    startedAt == null || finishedAt == null || finishedAt < startedAt -> null
    else -> finishedAt - startedAt
}
