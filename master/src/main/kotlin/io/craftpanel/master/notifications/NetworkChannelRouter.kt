package io.craftpanel.master.notifications

import io.craftpanel.master.auth.ScopeType
import io.craftpanel.master.service.repo.NotificationChannelRepository
import io.craftpanel.master.service.repo.ServerRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import kotlin.time.Clock

/**
 * Chooses the outbound channels for an alert and records per-channel health.
 *
 * Server alerts go to their network's channels. Node alerts are infrastructure-only: they reach a
 * network channel solely when that channel opted in via `include_node_alerts` and the network has at
 * least one server on the affected node.
 */
class NetworkChannelRouter(private val channelRepository: NotificationChannelRepository, private val serverRepository: ServerRepository, private val sender: NotificationChannelSender) {

    private val log = LoggerFactory.getLogger(NetworkChannelRouter::class.java)

    private val concurrency = Semaphore(4)

    fun channelsFor(notification: AlertNotification): List<NotificationChannelRow> = when (notification.scope) {
        ScopeType.SERVER -> notification.networkId?.let { channelRepository.listEnabledByNetworks(listOf(it)) } ?: emptyList()

        ScopeType.NODE -> {
            val networkIds = serverRepository.listByNodeId(notification.scopeId)
                .mapNotNull { it.networkId }
                .distinct()
            channelRepository.listEnabledByNetworks(networkIds)
                .filter { it.includeNodeAlerts }
        }

        else -> emptyList()
    }

    suspend fun deliver(notification: AlertNotification) {
        val channels = channelsFor(notification)
        if (channels.isEmpty()) return
        supervisorScope {
            for (channel in channels) {
                launch(Dispatchers.IO) {
                    concurrency.withPermit {
                        when (val outcome = sender.send(channel, notification)) {
                            DeliveryOutcome.Success -> channelRepository.recordSuccess(channel.id, Clock.System.now())

                            is DeliveryOutcome.Failure -> {
                                channelRepository.recordFailure(channel.id, outcome.message)
                                log.warn("Channel {} ({}) failed: {}", channel.id, channel.type, outcome.message)
                            }
                        }
                    }
                }
            }
        }
    }

    suspend fun test(channel: NotificationChannelRow, networkName: String?): DeliveryOutcome = withContext(Dispatchers.IO) {
        sender.test(channel, networkName)
    }
}
