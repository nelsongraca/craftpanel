package io.craftpanel.master.domain

import kotlinx.serialization.Serializable
import kotlin.time.Instant

@Serializable
enum class NodeHealth {

    HEALTHY,
    DEGRADED,
    UNREACHABLE
}

sealed class AgentEvent {
    data class ServerStatusEvent(val serverId: String, val status: ServerStatus) : AgentEvent()

    data class NodeStatusEvent(val nodeId: String, val health: NodeHealth) : AgentEvent()

    data class BackupProgressEvent(val serverId: String, val backupId: String, val percentComplete: Int) : AgentEvent()

    data class BackupCompleteEvent(
        val serverId: String,
        val backupId: String,
        val success: Boolean,
        val sizeBytes: Long,
        val errorMessage: String,
        val completedAt: Instant,
        /** Absolute path of the archive on the node; empty for failed backups. Needed to purge the file later. */
        val filePath: String = ""
    ) : AgentEvent()

    data class AlertFiredEvent(
        val eventId: String,
        val thresholdId: String,
        val scopeType: String,
        val scopeId: String,
        val metric: String,
        val message: String,
        val firedAt: String,
        val resolvedAt: String?
    ) : AgentEvent()

    data class RsyncReadyEvent(val migrationId: String, val rsyncPassword: String) : AgentEvent()

    data class RsyncProgressEvent(val migrationId: String, val isFinalPass: Boolean, val percentComplete: Int, val bytesTransferred: Long, val phase: String) : AgentEvent()

    data class RsyncCompleteEvent(val migrationId: String, val isFinalPass: Boolean, val success: Boolean, val errorMessage: String) : AgentEvent()

    /** Dashboard progress for a clone data copy; [cloneId] is the `server_clones` job id. */
    data class CloneProgressEvent(val serverId: String, val cloneId: String, val status: String, val percentComplete: Int, val bytesTransferred: Long, val error: String?, val recordedAt: Instant) :
        AgentEvent()

    data class NodeMetricsEvent(
        val nodeId: String,
        val cpuPercent: Double,
        val ramUsedMb: Int,
        val ramTotalMb: Int,
        val netInBytes: Long,
        val netOutBytes: Long,
        val diskUsedBytes: Long,
        val diskTotalBytes: Long,
        val recordedAt: Instant
    ) : AgentEvent()

    data class ContainerMetricsEvent(
        val serverId: String,
        val cpuPercent: Double,
        val ramUsedMb: Int,
        val netInBytes: Long,
        val netOutBytes: Long,
        val blockInBytes: Long,
        val blockOutBytes: Long,
        val recordedAt: Instant,
        val heapUsedBytes: Long? = null,
        val heapMaxBytes: Long? = null,
        val nonHeapUsedBytes: Long? = null
    ) : AgentEvent()

    data class PlayerUpdateEvent(val serverId: String, val playerCount: Int, val playerNames: List<String>, val recordedAt: Instant) : AgentEvent()

    /**
     * Apparent size of a server's data directory, sampled slowly by the agent. Latest-value only —
     * persisted onto the server row, not into a time series.
     */
    data class ServerDiskUsageEvent(val serverId: String, val usedBytes: Long, val recordedAt: Instant) : AgentEvent()
}
