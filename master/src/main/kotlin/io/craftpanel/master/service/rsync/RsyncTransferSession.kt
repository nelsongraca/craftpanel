package io.craftpanel.master.service.rsync

import io.craftpanel.common.ContainerNames
import io.craftpanel.master.domain.AgentEvent
import io.craftpanel.master.service.AgentGateway
import io.craftpanel.master.service.PortAllocator
import io.craftpanel.proto.masterMessage
import io.craftpanel.proto.prepareRsyncReceiveCommand
import io.craftpanel.proto.removeContainerCommand
import io.craftpanel.proto.startRsyncCommand
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** The immutable facts one rsync transfer needs. */
data class RsyncTransferSpec(
    /** Opaque transfer id both agents echo back on ready/progress/complete events. */
    val transferId: String,
    /** Server name used by `PrepareRsyncReceive`; for clone this is the new server. */
    val serverId: String,
    /** Source server the sender should read from; null for migration (same as [serverId]). */
    val sourceServerId: String? = null,
    val sourceNodeId: Uuid,
    val targetNodeId: Uuid,
    val targetPrivateIp: String,
    val rsyncImage: String,
    val containerNamePrefix: String
)

/** A failure of one rsync transfer step (disconnected node, timeout, remote rsync failure). */
class RsyncTransferException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Progress reported by the agent for one pass. */
data class RsyncPassProgress(val isFinalPass: Boolean, val percentComplete: Int, val bytesTransferred: Long, val phase: String)

/**
 * One rsync transfer from a source node to a short-lived receiver on a target node. Owns the full
 * protocol: port allocation, receiver preparation + ready correlation, sending the start command,
 * correlating progress/complete by transfer id + pass, and best-effort cleanup of the receiver
 * container and port. Migration steps and the clone data copy both delegate here.
 *
 * A session is single-use: allocate → prepare → one or more passes → close.
 */
class RsyncTransferSession(private val spec: RsyncTransferSpec, private val gateway: AgentGateway, private val portAllocator: PortAllocator, private val scope: CoroutineScope) {

    private val log = LoggerFactory.getLogger(RsyncTransferSession::class.java)
    private val names = ContainerNames(spec.containerNamePrefix)
    private val lock = Any()

    private var port: Int? = null
    private var password: String? = null

    /** True once the agent accepted the prepare command, so cleanup must remove the receiver. */
    private var receiverRequested = false

    /**
     * Loopback for a same-node transfer — a bridge-networked sender would reach itself, so the
     * agent runs the sender with host networking for this destination (ADR-0009).
     */
    val destinationIp: String get() = if (spec.sourceNodeId == spec.targetNodeId) "127.0.0.1" else spec.targetPrivateIp

    val allocatedPort: Int? get() = synchronized(lock) { port }

    /** Reserves a host port on the target node. Idempotent: returns the already-allocated port. */
    fun allocatePort(): Int = synchronized(lock) {
        port ?: RsyncPortAllocator.allocate(portAllocator, spec.targetNodeId).also { port = it }
    }

    /**
     * Starts the receiver on the target node and waits for the agent's `RsyncReady` event, storing
     * the one-time password for subsequent passes.
     */
    suspend fun prepareReceiver(timeout: Duration = 60.seconds) {
        val receiverPort = requirePort()
        val ready = Channel<AgentEvent.RsyncReadyEvent>(1)
        val job = scope.launch {
            gateway.agentEvents.filterIsInstance<AgentEvent.RsyncReadyEvent>()
                .collect { event -> if (event.migrationId == spec.transferId) ready.trySend(event) }
        }
        try {
            val sent = gateway.sendToNode(
                spec.targetNodeId.toString(),
                masterMessage {
                    prepareRsyncReceive = prepareRsyncReceiveCommand {
                        migrationId = spec.transferId
                        serverId = spec.serverId
                        this.port = receiverPort
                        rsyncImage = spec.rsyncImage
                    }
                }
            )
            if (!sent) throw RsyncTransferException("Target node is not connected")
            synchronized(lock) { receiverRequested = true }
            val event = withTimeoutOrNull(timeout) { ready.receive() }
                ?: throw RsyncTransferException("Timed out waiting for the rsync receiver on the target node")
            synchronized(lock) { password = event.rsyncPassword }
        } finally {
            job.cancel()
            ready.close()
        }
    }

    /**
     * Runs one rsync pass, correlating progress callbacks and the completion event for this pass.
     * Throws on disconnected source, timeout or a remote rsync failure.
     */
    suspend fun runPass(isFinalPass: Boolean, timeout: Duration, include: List<String> = emptyList(), exclude: List<String> = emptyList(), onProgress: suspend (RsyncPassProgress) -> Unit = {}) {
        val receiverPort = requirePort()
        val receiverPassword = synchronized(lock) { password }
            ?: throw RsyncTransferException("Rsync receiver is not prepared")
        val complete = Channel<AgentEvent.RsyncCompleteEvent>(1)
        val progressJob = scope.launch {
            gateway.agentEvents.filterIsInstance<AgentEvent.RsyncProgressEvent>()
                .collect { event ->
                    if (event.migrationId == spec.transferId && event.isFinalPass == isFinalPass) {
                        onProgress(RsyncPassProgress(event.isFinalPass, event.percentComplete, event.bytesTransferred, event.phase))
                    }
                }
        }
        val completeJob = scope.launch {
            gateway.agentEvents.filterIsInstance<AgentEvent.RsyncCompleteEvent>()
                .collect { event ->
                    if (event.migrationId == spec.transferId && event.isFinalPass == isFinalPass) {
                        complete.trySend(event)
                    }
                }
        }
        try {
            val sent = gateway.sendToNode(
                spec.sourceNodeId.toString(),
                masterMessage {
                    startRsync = startRsyncCommand {
                        migrationId = spec.transferId
                        serverId = spec.serverId
                        destinationIp = this@RsyncTransferSession.destinationIp
                        destinationPort = receiverPort
                        rsyncPassword = receiverPassword
                        rsyncImage = spec.rsyncImage
                        this.isFinalPass = isFinalPass
                        includePatterns.addAll(include)
                        excludePatterns.addAll(exclude)
                        spec.sourceServerId?.let { sourceServerId = it }
                    }
                }
            )
            if (!sent) throw RsyncTransferException("Source node is not connected")
            val result = withTimeoutOrNull(timeout) { complete.receive() }
                ?: throw RsyncTransferException(
                    if (isFinalPass) "Timed out waiting for final rsync" else "Timed out waiting for rsync to finish"
                )
            if (!result.success) {
                throw RsyncTransferException(
                    result.errorMessage.ifBlank { if (isFinalPass) "Final rsync failed" else "Rsync failed" }
                )
            }
        } finally {
            progressJob.cancel()
            completeJob.cancel()
            complete.close()
        }
    }

    /** Best-effort cleanup: remove the receiver container and release the reserved port. Never throws. */
    fun close() {
        val requested = synchronized(lock) {
            val wasRequested = receiverRequested
            receiverRequested = false
            wasRequested
        }
        if (requested) {
            runCatching {
                gateway.sendToNode(
                    spec.targetNodeId.toString(),
                    masterMessage {
                        removeContainer = removeContainerCommand {
                            containerName = names.rsyncReceive(spec.transferId)
                            force = true
                        }
                    }
                )
            }.onFailure { log.debug("Failed to remove rsync receiver for {}: {}", spec.transferId, it.message) }
        }
        val released = synchronized(lock) {
            val current = port
            port = null
            password = null
            current
        }
        if (released != null) {
            runCatching { RsyncPortAllocator.release(spec.targetNodeId, released) }
                .onFailure { log.debug("Failed to release rsync port {} for {}: {}", released, spec.transferId, it.message) }
        }
    }

    private fun requirePort(): Int = synchronized(lock) { port }
        ?: throw RsyncTransferException("Rsync port has not been allocated")
}
