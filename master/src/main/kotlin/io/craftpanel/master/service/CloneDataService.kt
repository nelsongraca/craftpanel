package io.craftpanel.master.service

import io.craftpanel.common.ContainerNames
import io.craftpanel.master.domain.AgentEvent
import io.craftpanel.master.domain.ServerStatus
import io.craftpanel.master.service.migration.RsyncPortAllocator
import io.craftpanel.master.service.repo.EnvVarsRepository
import io.craftpanel.master.service.repo.NodeRepository
import io.craftpanel.master.service.repo.ServerCloneRepository
import io.craftpanel.master.service.repo.ServerCloneRow
import io.craftpanel.master.service.repo.ServerRepository
import io.craftpanel.proto.masterMessage
import io.craftpanel.proto.prepareRsyncReceiveCommand
import io.craftpanel.proto.removeContainerCommand
import io.craftpanel.proto.startRsyncCommand
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** Wire shape of the optional data-copy block on a clone request. */
@Serializable
data class CloneDataCopy(
    /** "all" | "config" | "custom". */
    val mode: String,
    /**
     * rsync include patterns; non-empty turns the copy into an allowlist. Nullable because some
     * generated clients serialise an omitted list as `null` rather than `[]`.
     */
    val include: List<String>? = null,
    val exclude: List<String>? = null
)

/** Progress/state of a clone data-copy job, surfaced on server responses and the dashboard. */
@Serializable
data class CloneJobStatus(
    val id: String,
    val status: String, // RUNNING | COMPLETED | FAILED
    val percent: Int,
    @SerialName("bytes_transferred") val bytesTransferred: Long,
    val error: String? = null
)

/** Validated, preset-expanded selection for a clone data copy. */
data class CloneSelection(val mode: String, val include: List<String>, val exclude: List<String>)

/**
 * Orchestrates the optional data-copy step of a server clone. The config half of a clone is
 * synchronous ([ServerProvisioning.clone]); this service runs the disk copy afterwards as an async
 * job, because a world can be tens of gigabytes.
 *
 * The transfer reuses the migration rsync machinery: a short-lived rsyncd receiver on the target
 * node, a sender container on the source node, and a single non-final pass. A same-node clone runs
 * the sender with `--network host` so `127.0.0.1` reaches the host-bound receiver port; a
 * cross-node clone dials the target node's private IP.
 *
 * The new server must not be started until the copy finishes, otherwise the container would
 * generate a fresh world over the copy — [isCopying] is the guard lifecycle callers check.
 */
class CloneDataService(
    private val cloneRepository: ServerCloneRepository,
    private val serverRepository: ServerRepository,
    private val nodeRepository: NodeRepository,
    private val envVarsRepository: EnvVarsRepository,
    private val portAllocator: PortAllocator,
    private val gateway: AgentGateway,
    private val scope: CoroutineScope,
    private val containerNamePrefix: String = ContainerNames.DEFAULT_PREFIX,
    private val rsyncImage: String = "alpine",
    private val readyTimeout: Duration = 60.seconds,
    private val transferTimeout: Duration = 4.hours
) {

    private val log = LoggerFactory.getLogger(CloneDataService::class.java)
    private val names = ContainerNames(containerNamePrefix)

    /** Live job handles, so a delete/cancel can actually stop the transfer instead of orphaning it. */
    private val running = ConcurrentHashMap<Uuid, Job>()

    /** Last reported progress per clone job; the DB only stores status, not byte counters. */
    private val progress = ConcurrentHashMap<Uuid, ProgressSnapshot>()

    private data class ProgressSnapshot(val percent: Int, val bytes: Long)

    // ── Validation / preset expansion ─────────────────────────────────────────

    /**
     * Validates [copy] against the source server and expands preset modes into rsync filter
     * patterns. Throws [UnprocessableException] on anything the agent must not be asked to run.
     * Called *before* the server row is created so a bad selection never leaves a stray server.
     */
    fun resolve(sourceServerId: Uuid, copy: CloneDataCopy): CloneSelection {
        val mode = copy.mode.trim().lowercase()
        if (mode !in MODES) throw UnprocessableException("Invalid data_copy mode: ${copy.mode}")

        return when (mode) {
            "all" -> CloneSelection(mode, emptyList(), emptyList())

            "config" -> {
                val level = envVarsRepository.getEnvVars(sourceServerId)
                    .firstOrNull { it.key == "LEVEL" }
                    ?.value
                    ?.takeIf { it.isNotBlank() }
                    ?: "world"
                // Worlds are the one thing an upgrade-testing clone must not inherit. Everything
                // else (plugin configs, ops/whitelist, server.properties) comes across.
                val excludes = listOf(
                    "/$level/",
                    "/${level}_nether/",
                    "/${level}_the_end/",
                    "/logs/",
                    "/crash-reports/",
                    "/backups/",
                    "*.log"
                )
                CloneSelection(mode, emptyList(), excludes)
            }

            else -> {
                val include = copy.include.orEmpty()
                val exclude = copy.exclude.orEmpty()
                validatePatterns(include, "include")
                validatePatterns(exclude, "exclude")
                // An include list is an allowlist: traverse every directory, then copy only what
                // matches, excluding the rest.
                if (include.isEmpty()) {
                    CloneSelection(mode, emptyList(), exclude)
                } else {
                    CloneSelection(
                        mode,
                        listOf("*/") + include,
                        exclude + listOf("*")
                    )
                }
            }
        }
    }

    private fun validatePatterns(patterns: List<String>, field: String) {
        if (patterns.size > MAX_PATTERNS) {
            throw UnprocessableException("data_copy.$field must contain at most $MAX_PATTERNS patterns")
        }
        patterns.forEach { raw ->
            val pattern = raw.trim()
            if (pattern.isEmpty()) throw UnprocessableException("data_copy.$field contains a blank pattern")
            if (pattern.length > MAX_PATTERN_LENGTH) {
                throw UnprocessableException("data_copy.$field pattern is longer than $MAX_PATTERN_LENGTH characters")
            }
            if (pattern.contains('\u0000')) {
                throw UnprocessableException("data_copy.$field pattern contains a NUL character")
            }
            if (pattern.split('/', '\\').any { it == ".." }) {
                throw UnprocessableException("data_copy.$field pattern must not contain '..'")
            }
        }
    }

    // ── Job lifecycle ─────────────────────────────────────────────────────────

    /** Starts the copy for a freshly provisioned [serverId]. Returns the persisted job. */
    fun start(serverId: Uuid, sourceServerId: Uuid, selection: CloneSelection): ServerCloneRow {
        val server = serverRepository.findById(serverId)
            ?: throw NotFoundException("Server not found")
        val source = serverRepository.findById(sourceServerId)
            ?: throw NotFoundException("Source server not found")
        if (cloneRepository.findActiveForServer(serverId) != null) {
            throw ConflictException("A data copy is already running for this server")
        }
        if (ServerStatus.fromDb(server.status).isRunning) {
            throw ConflictException("Server must be stopped before copying data")
        }

        val job = cloneRepository.create(
            serverId = serverId,
            sourceServerId = sourceServerId,
            sourceNodeId = source.nodeId,
            targetNodeId = server.nodeId,
            mode = selection.mode,
            includePatterns = selection.include.joinToString("\n"),
            excludePatterns = selection.exclude.joinToString("\n")
        )
        launch(job, selection.include, selection.exclude)
        return job
    }

    /**
     * Re-runs the most recent data copy for [serverId] with its original selection. Used by the
     * "retry" action after a failure; the server is kept (empty or partially populated) meanwhile.
     */
    fun retry(serverId: Uuid): ServerCloneRow {
        if (cloneRepository.findActiveForServer(serverId) != null) {
            throw ConflictException("A data copy is already running for this server")
        }
        val previous = cloneRepository.findLatestForServer(serverId)
            ?: throw NotFoundException("No data copy to retry for this server")
        val server = serverRepository.findById(serverId)
            ?: throw NotFoundException("Server not found")
        val source = serverRepository.findById(previous.sourceServerId)
            ?: throw NotFoundException("Source server not found")

        val include = previous.includePatterns.lines().filter { it.isNotBlank() }
        val exclude = previous.excludePatterns.lines().filter { it.isNotBlank() }
        val job = cloneRepository.create(
            serverId = serverId,
            sourceServerId = previous.sourceServerId,
            sourceNodeId = source.nodeId,
            targetNodeId = server.nodeId,
            mode = previous.mode,
            includePatterns = previous.includePatterns,
            excludePatterns = previous.excludePatterns
        )
        launch(job, include, exclude)
        return job
    }

    /** Cancels an in-flight copy (e.g. the cloned server is being deleted). */
    fun cancelFor(serverId: Uuid) {
        running.remove(serverId)?.cancel()
        cloneRepository.cancelActiveForServer(serverId, "Cancelled")
        progress.remove(serverId)
    }

    fun isCopying(serverId: Uuid): Boolean = cloneRepository.findActiveForServer(serverId) != null

    /**
     * Latest job state for the server, including a terminal `COMPLETED`/`FAILED` result so clients
     * can show the outcome. Null only when the server never had a data copy.
     */
    fun statusFor(serverId: Uuid): CloneJobStatus? {
        val row = cloneRepository.findLatestForServer(serverId) ?: return null
        val snapshot = progress[row.serverId]
        return CloneJobStatus(
            id = row.id.toString(),
            status = row.status,
            percent = snapshot?.percent ?: if (row.status == STATUS_COMPLETED) 100 else 0,
            bytesTransferred = snapshot?.bytes ?: 0L,
            error = row.error
        )
    }

    /** Source server of the most recent copy, so the retry route can re-check source permissions. */
    fun latestSourceId(serverId: Uuid): Uuid? = cloneRepository.findLatestForServer(serverId)?.sourceServerId

    /** Active jobs keyed by server id, for list-page badges without an N+1 query. */
    fun activeStatuses(): Map<Uuid, CloneJobStatus> = cloneRepository.findAllActive().associate { row ->
        val snapshot = progress[row.serverId]
        row.serverId to CloneJobStatus(
            id = row.id.toString(),
            status = row.status,
            percent = snapshot?.percent ?: 0,
            bytesTransferred = snapshot?.bytes ?: 0L,
            error = row.error
        )
    }

    // ── Transfer ──────────────────────────────────────────────────────────────

    private fun launch(job: ServerCloneRow, include: List<String>, exclude: List<String>) {
        val handle = scope.launch {
            try {
                runTransfer(job, include, exclude)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.error("Clone ${job.id}: data copy failed", e)
                fail(job, e.message ?: "Unknown error")
            } finally {
                running.remove(job.serverId)
            }
        }
        running[job.serverId] = handle
    }

    private suspend fun runTransfer(job: ServerCloneRow, include: List<String>, exclude: List<String>) {
        val jobId = job.id.toString()
        val targetNode = nodeRepository.findById(job.targetNodeId)
            ?: return fail(job, "Target node no longer exists")
        val sameNode = job.sourceNodeId == job.targetNodeId
        val destIp = if (sameNode) "127.0.0.1" else targetNode.privateIp

        val port = try {
            RsyncPortAllocator.allocate(portAllocator, job.targetNodeId)
        } catch (e: Exception) {
            return fail(job, "Port allocation failed: ${e.message}")
        }

        try {
            val ready = Channel<AgentEvent.RsyncReadyEvent>(Channel.BUFFERED)
            val complete = Channel<AgentEvent.RsyncCompleteEvent>(Channel.BUFFERED)
            var lastPercent = -1
            val events = scope.launch {
                gateway.agentEvents.collect { event ->
                    when (event) {
                        is AgentEvent.RsyncReadyEvent ->
                            if (event.migrationId == jobId) ready.trySend(event)

                        is AgentEvent.RsyncCompleteEvent ->
                            if (event.migrationId == jobId) complete.trySend(event)

                        is AgentEvent.RsyncProgressEvent -> if (event.migrationId == jobId) {
                            if (event.percentComplete != lastPercent) {
                                lastPercent = event.percentComplete
                                reportProgress(job, event.percentComplete, event.bytesTransferred)
                            }
                        }

                        else -> {}
                    }
                }
            }

            try {
                emitProgress(job, STATUS_RUNNING, 0, 0L, null)

                val prepared = gateway.sendToNode(
                    job.targetNodeId.toString(),
                    masterMessage {
                        prepareRsyncReceive = prepareRsyncReceiveCommand {
                            migrationId = jobId
                            serverId = job.serverId.toString()
                            this.port = port
                            rsyncImage = this@CloneDataService.rsyncImage
                        }
                    }
                )
                if (!prepared) return fail(job, "Target node is not connected")

                val readyEvent = withTimeoutOrNull(readyTimeout) { ready.receive() }
                    ?: return fail(job, "Timed out waiting for the rsync receiver on the target node")

                val started = gateway.sendToNode(
                    job.sourceNodeId.toString(),
                    masterMessage {
                        startRsync = startRsyncCommand {
                            migrationId = jobId
                            serverId = job.serverId.toString()
                            sourceServerId = job.sourceServerId.toString()
                            this.destinationIp = destIp
                            destinationPort = port
                            rsyncPassword = readyEvent.rsyncPassword
                            rsyncImage = this@CloneDataService.rsyncImage
                            isFinalPass = false
                            includePatterns.addAll(include)
                            excludePatterns.addAll(exclude)
                        }
                    }
                )
                if (!started) return fail(job, "Source node is not connected")

                val done = withTimeoutOrNull(transferTimeout) { complete.receive() }
                    ?: return fail(job, "Timed out waiting for the data copy to finish")
                if (!done.success) return fail(job, done.errorMessage.ifBlank { "rsync failed" })

                cloneRepository.updateStatus(job.id, STATUS_COMPLETED)
                emitProgress(job, STATUS_COMPLETED, 100, progress[job.serverId]?.bytes ?: 0L, null)
                log.info("Clone $jobId: data copy completed (${progress[job.serverId]?.bytes ?: 0L} bytes)")
            } finally {
                events.cancel()
                ready.close()
                complete.close()
            }
        } finally {
            removeReceiver(job)
            RsyncPortAllocator.release(job.targetNodeId, port)
        }
    }

    private suspend fun removeReceiver(job: ServerCloneRow) {
        runCatching {
            gateway.sendToNode(
                job.targetNodeId.toString(),
                masterMessage {
                    removeContainer = removeContainerCommand {
                        containerName = names.rsyncReceive(job.id.toString())
                        force = true
                    }
                }
            )
        }
    }

    private suspend fun fail(job: ServerCloneRow, reason: String) {
        cloneRepository.updateStatus(job.id, STATUS_FAILED, reason)
        emitProgress(job, STATUS_FAILED, progress[job.serverId]?.percent ?: 0, progress[job.serverId]?.bytes ?: 0L, reason)
        log.warn("Clone ${job.id}: data copy failed — $reason")
    }

    private fun reportProgress(job: ServerCloneRow, percent: Int, bytes: Long) {
        progress[job.serverId] = ProgressSnapshot(percent, bytes)
        scope.launch { emitProgress(job, STATUS_RUNNING, percent, bytes, null) }
    }

    private suspend fun emitProgress(job: ServerCloneRow, status: String, percent: Int, bytes: Long, error: String?) {
        gateway.emit(
            AgentEvent.CloneProgressEvent(
                serverId = job.serverId.toString(),
                cloneId = job.id.toString(),
                status = status,
                percentComplete = percent,
                bytesTransferred = bytes,
                error = error,
                recordedAt = Clock.System.now()
            )
        )
    }

    private companion object {
        val MODES = setOf("all", "config", "custom")
        const val MAX_PATTERNS = 50
        const val MAX_PATTERN_LENGTH = 200
        const val STATUS_RUNNING = "RUNNING"
        const val STATUS_COMPLETED = "COMPLETED"
        const val STATUS_FAILED = "FAILED"
    }
}
