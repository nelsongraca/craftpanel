package io.craftpanel.master.notifications

import io.craftpanel.master.auth.AccessResolver
import io.craftpanel.master.auth.Permission
import io.craftpanel.master.auth.ScopeType
import io.craftpanel.master.domain.AgentEvent
import io.craftpanel.master.service.repo.NetworkRepository
import io.craftpanel.master.service.repo.NodeRepository
import io.craftpanel.master.service.repo.PushSubscriptionRepository
import io.craftpanel.master.service.repo.ServerRepository
import org.slf4j.LoggerFactory
import kotlin.uuid.Uuid

/**
 * Resolves the routing context for an alert at delivery time: names for the message, the owning
 * network for per-network channels, and the click-through path. Returns null when the subject no
 * longer exists (deleted server/node) — there is nothing meaningful to deliver.
 */
class AlertContextFactory(private val serverRepository: ServerRepository, private val nodeRepository: NodeRepository, private val networkRepository: NetworkRepository) {

    private val log = LoggerFactory.getLogger(AlertContextFactory::class.java)

    fun build(event: AgentEvent.AlertFiredEvent): AlertNotification? {
        val scopeId = runCatching { Uuid.parse(event.scopeId) }.getOrNull() ?: return null
        return when (runCatching { ScopeType.valueOf(event.scopeType) }.getOrNull()) {
            ScopeType.SERVER -> {
                val server = serverRepository.findById(scopeId) ?: run {
                    log.debug("Dropping alert for missing server {}", scopeId)
                    return null
                }
                val network = server.networkId?.let { networkRepository.findById(it) }
                AlertNotification.from(
                    event = event,
                    targetName = server.displayName.ifBlank { server.name },
                    networkId = server.networkId,
                    networkName = network?.name,
                    urlPath = "/servers/$scopeId"
                )
            }

            ScopeType.NODE -> {
                val node = nodeRepository.findById(scopeId)
                AlertNotification.from(
                    event = event,
                    targetName = node?.displayName?.ifBlank { node.hostname } ?: "node",
                    networkId = null,
                    networkName = null,
                    urlPath = "/nodes/$scopeId"
                )
            }

            else -> null
        }
    }
}

/**
 * Which users may receive an alert. Server alerts follow the `server.alerts` grant on the server's
 * scope; node alerts follow the global `node.alerts` grant. Node management (`system.nodes`) is a
 * separate concern and deliberately does not imply alert access.
 */
class AlertAudienceResolver(private val subscriptionRepository: PushSubscriptionRepository, private val accessResolver: AccessResolver) {

    fun resolve(notification: AlertNotification): List<PushSubscriptionRow> {
        val subscriptions = subscriptionRepository.listAll()
        if (subscriptions.isEmpty()) return emptyList()
        return when (notification.scope) {
            ScopeType.SERVER -> subscriptions.filter {
                accessResolver.hasPermission(
                    it.userId,
                    Permission.SERVER_ALERTS,
                    serverId = notification.scopeId,
                    networkId = notification.networkId
                )
            }

            ScopeType.NODE -> subscriptions.filter {
                accessResolver.hasPermission(it.userId, Permission.NODE_ALERTS)
            }

            else -> emptyList()
        }
    }
}
