package io.craftpanel.master.service

import io.craftpanel.common.ContainerNames
import io.craftpanel.master.domain.AgentEvent
import io.craftpanel.master.domain.DesiredStatus
import io.craftpanel.master.domain.ServerStatus
import io.craftpanel.master.service.repo.ServerView
import io.craftpanel.master.service.repo.disabledReason
import io.craftpanel.master.service.repo.isDisabled
import io.craftpanel.proto.MasterMessage
import io.craftpanel.proto.masterMessage
import io.craftpanel.proto.removeContainerCommand
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterIsInstance
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class ContainerLifecycle(
    private val gateway: AgentGateway,
    private val serverIntent: ServerIntent,
    private val specSync: ServerSpecSync,
    private val containerNamePrefix: String = ContainerNames.DEFAULT_PREFIX,
    private val stopTimeout: Duration = 45.seconds,
    private val startTimeout: Duration = 30.seconds,
    private val removeTimeout: Duration = 10.seconds
) {

    private val names = ContainerNames(containerNamePrefix)

    // ── Declarative desired-state (master intent setter) ──────────────────────

    fun sendRemove(server: ServerView, nodeId: String, force: Boolean = false): Boolean {
        val id = server.id
        return send(nodeId, removeContainerMessage(names.container(id.toString()), id.toString(), force))
    }

    // ── Await-based primitives (used by MigrationService for cross-node relocation) ─

    /**
     * Sets desired RUNNING and waits for the agent to report HEALTHY. [ServerIntent] reverts the
     * desired status on failure so a failed migration step does not strand an unstartable intent.
     */
    suspend fun start(server: ServerView, nodeId: String = server.nodeId.toString()) {
        ensureStartable(server)
        val id = server.id
        serverIntent.withIntent(id, DesiredStatus.RUNNING) {
            awaitStatus(id.toString(), ServerStatus.HEALTHY, startTimeout) {
                if (!specSync.sendDesiredState(server, DesiredStatus.RUNNING, nodeId)) {
                    throw BadGatewayException("Agent not connected")
                }
            }
            true
        }
    }

    /** Sets desired STOPPED and waits for the agent to report STOPPED. [ServerIntent] reverts the intent on failure. */
    suspend fun stop(server: ServerView, nodeId: String) {
        val id = server.id
        serverIntent.withIntent(id, DesiredStatus.STOPPED) {
            awaitStatus(id.toString(), ServerStatus.STOPPED, stopTimeout) {
                if (!specSync.sendDesiredState(server, DesiredStatus.STOPPED, nodeId)) {
                    throw BadGatewayException("Agent not connected")
                }
            }
            true
        }
    }

    suspend fun remove(server: ServerView, nodeId: String, force: Boolean = false) {
        val id = server.id
        awaitStatus(id.toString(), ServerStatus.STOPPED, removeTimeout) {
            if (!sendRemove(server, nodeId, force)) throw BadGatewayException("Agent not connected")
        }
    }

    // ── Core await primitive ──────────────────────────────────────────────────

    private suspend fun awaitStatus(serverId: String, expected: ServerStatus, timeout: Duration, sendCommand: () -> Unit): Unit = coroutineScope {
        val found = CompletableDeferred<Unit>()
        val job = launch {
            gateway.agentEvents
                .filterIsInstance<AgentEvent.ServerStatusEvent>()
                .collect { event ->
                    if (event.serverId == serverId) {
                        when {
                            event.status == expected ->
                                found.complete(Unit)

                            event.status == ServerStatus.UNHEALTHY ->
                                found.completeExceptionally(
                                    ContainerLifecycleException(
                                        "step failed: expected $expected, got UNHEALTHY (server $serverId)"
                                    )
                                )
                        }
                    }
                }
        }
        yield()
        sendCommand()
        try {
            withTimeoutOrNull(timeout) { found.await() }
                ?: throw ContainerLifecycleException(
                    "step timed out after $timeout waiting for $expected (server $serverId)"
                )
        } finally {
            job.cancel()
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun ensureStartable(server: ServerView) {
        if (server.isDisabled()) throw ConflictException(server.disabledReason())
    }

    private fun send(nodeId: String, msg: MasterMessage): Boolean = gateway.sendToNode(nodeId, msg)

    companion object {

        /**
         * The one builder for a server-container removal. [deleteData] additionally wipes the
         * server's data directory (permanent delete); [serverName] drives the servers-by-name
         * symlink overlay removal.
         */
        fun removeContainerMessage(containerName: String, serverId: String, force: Boolean, deleteData: Boolean = false, serverName: String = ""): MasterMessage = masterMessage {
            removeContainer = removeContainerCommand {
                this.serverId = serverId
                this.containerName = containerName
                this.force = force
                this.deleteData = deleteData
                if (serverName.isNotEmpty()) this.serverName = serverName
            }
        }
    }
}

class ContainerLifecycleException(message: String) : Exception(message)
