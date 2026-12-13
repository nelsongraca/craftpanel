package io.craftpanel.master.notifications

import io.craftpanel.master.service.repo.AlertThresholdChannelRepository
import io.craftpanel.master.service.repo.NotificationChannelRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import kotlin.time.Clock
import kotlin.uuid.Uuid

/**
 * Delivers an alert to exactly the channels attached to its threshold. Ownership scopes are only
 * used when the attachment is created; delivery has no further scope resolution.
 */
class ThresholdChannelRouter(
    private val thresholdChannelRepository: AlertThresholdChannelRepository,
    private val channelRepository: NotificationChannelRepository,
    private val sender: NotificationChannelSender
) {

    private val log = LoggerFactory.getLogger(ThresholdChannelRouter::class.java)

    private val concurrency = Semaphore(4)

    fun channelsFor(notification: AlertNotification): List<NotificationChannelRow> {
        val thresholdId = runCatching { Uuid.parse(notification.thresholdId) }.getOrNull() ?: return emptyList()
        val channelIds = thresholdChannelRepository.listChannelIds(thresholdId)
        if (channelIds.isEmpty()) return emptyList()
        return channelRepository.findByIds(channelIds)
            .filter { it.enabled }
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

    suspend fun test(channel: NotificationChannelRow): DeliveryOutcome = withContext(Dispatchers.IO) {
        sender.test(channel)
    }
}
