package io.craftpanel.master.service.migration

import io.craftpanel.master.database.schema.PortRegistry
import io.craftpanel.master.service.PortAllocator
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

/**
 * Reserves and releases a host port for a short-lived rsyncd receiver. Shared by migration (cross
 * node, one receiver) and clone data copy (same node or cross node) so the port registry has a
 * single owner and the release path can never drift between the two callers.
 */
object RsyncPortAllocator {

    fun allocate(portAllocator: PortAllocator, nodeId: Uuid): Int {
        val port = portAllocator.allocate(nodeId)
        transaction {
            PortRegistry.insert {
                it[PortRegistry.nodeId] = nodeId
                it[PortRegistry.port] = port
                it[PortRegistry.protocol] = "TCP"
            }
        }
        return port
    }

    fun release(nodeId: Uuid, port: Int) {
        transaction {
            PortRegistry.deleteWhere {
                (PortRegistry.nodeId eq nodeId) and
                    (PortRegistry.port eq port) and
                    (PortRegistry.protocol eq "TCP")
            }
        }
    }
}
