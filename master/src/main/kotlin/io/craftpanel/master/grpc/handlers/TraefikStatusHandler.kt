package io.craftpanel.master.grpc.handlers

import io.craftpanel.master.service.TraefikStatus
import io.craftpanel.master.service.TraefikStatusStore
import io.craftpanel.proto.AgentMessage
import io.craftpanel.proto.NodeStateSnapshot
import org.slf4j.LoggerFactory

/**
 * Records the managed Traefik liveness/update/port state an agent reports, either as the opening
 * node-state snapshot or as a live [AgentMessage.traefikStatus] change.
 */
class TraefikStatusHandler(private val store: TraefikStatusStore) {

    private val log = LoggerFactory.getLogger(TraefikStatusHandler::class.java)

    fun handle(msg: AgentMessage, nodeId: String) {
        if (!msg.hasTraefikStatus()) {
            log.warn("TraefikStatusHandler called with non-traefikStatus message: ${msg.payloadCase}")
            return
        }
        val status = msg.traefikStatus
        store.update(
            nodeId,
            TraefikStatus(
                running = status.running,
                updateAvailable = status.updateAvailable,
                httpPort = status.httpPort.takeIf { it in 1..65535 } ?: TraefikStatus.DEFAULT_HTTP_PORT
            )
        )
    }

    fun handleSnapshot(snapshot: NodeStateSnapshot, nodeId: String) {
        store.update(
            nodeId,
            TraefikStatus(
                running = snapshot.traefikRunning,
                updateAvailable = snapshot.traefikUpdateAvailable,
                httpPort = snapshot.traefikHttpPort.takeIf { it in 1..65535 } ?: TraefikStatus.DEFAULT_HTTP_PORT
            )
        )
    }

    fun clear(nodeId: String) {
        store.clear(nodeId)
    }
}
