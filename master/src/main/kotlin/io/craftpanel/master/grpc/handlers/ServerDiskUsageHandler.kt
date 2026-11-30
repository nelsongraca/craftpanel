package io.craftpanel.master.grpc.handlers

import io.craftpanel.master.domain.AgentEvent
import io.craftpanel.proto.AgentMessage
import kotlinx.coroutines.flow.MutableSharedFlow
import org.slf4j.LoggerFactory

/**
 * Per-server data directory size, sampled slowly by the agent (one server at a time). Purely a
 * latest-value signal: [io.craftpanel.master.service.NodeObserver] overwrites the server row, so a
 * missed message costs freshness, never correctness.
 */
class ServerDiskUsageHandler(private val agentEvents: MutableSharedFlow<AgentEvent>) {

    private val log = LoggerFactory.getLogger(ServerDiskUsageHandler::class.java)

    suspend fun handle(msg: AgentMessage) {
        if (!msg.hasDiskUsage()) {
            log.warn("ServerDiskUsageHandler called with non-diskUsage message: ${msg.payloadCase}")
            return
        }
        val diskUsage = msg.diskUsage
        val recordedAt = recordedAtOrNow(diskUsage.hasRecordedAt(), diskUsage.recordedAt)
        val event = AgentEvent.ServerDiskUsageEvent(
            serverId = diskUsage.serverId,
            usedBytes = diskUsage.usedBytes,
            recordedAt = recordedAt
        )
        agentEvents.tryEmitTelemetry(event, log, diskUsage.serverId)
    }
}
