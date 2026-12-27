package io.craftpanel.master.service

import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/** Managed Traefik liveness, update availability and bound host port reported by an agent. */
data class TraefikStatus(val running: Boolean, val updateAvailable: Boolean, val httpPort: Int = DEFAULT_HTTP_PORT) {
    companion object {
        const val DEFAULT_HTTP_PORT = 19132
    }
}

/**
 * In-memory per-node managed Traefik state. Not persisted: the agent re-reports it on every
 * (re)connect in the node-state snapshot and on every change; a stale entry is cleared on
 * disconnect.
 */
class TraefikStatusStore {

    private val statuses = ConcurrentHashMap<String, TraefikStatus>()

    fun update(nodeId: String, status: TraefikStatus) {
        statuses[nodeId] = status
    }

    fun get(nodeId: String): TraefikStatus? = statuses[nodeId]

    fun clear(nodeId: String) {
        statuses.remove(nodeId)
    }

    /**
     * Host ports the managed Traefik owns on [nodeId]. Defaults to 19132 before the agent has
     * reported, so an early server extra-port allocation can never steal the default ingress port;
     * once the agent reports a custom TRAEFIK_HTTP_PORT, that port is reserved too.
     */
    fun reservedPorts(nodeId: Uuid): Set<Int> = setOf(statuses[nodeId.toString()]?.httpPort ?: TraefikStatus.DEFAULT_HTTP_PORT)
}
