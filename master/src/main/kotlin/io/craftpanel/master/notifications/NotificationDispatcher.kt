package io.craftpanel.master.notifications

import io.craftpanel.master.domain.AgentEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import org.slf4j.LoggerFactory

/**
 * Single outbound-alert consumer. It must not perform network I/O inside the `SharedFlow` collector:
 * the bus has a suspend-overflow buffer shared with every dashboard socket, so a slow SMTP/webhook
 * would eventually stall the gRPC emitters. The collector therefore only moves events onto an
 * unbounded in-process queue; workers do the rest.
 */
class NotificationDispatcher(
    private val agentEvents: SharedFlow<AgentEvent>,
    private val contextFactory: AlertContextFactory,
    private val webPushSender: WebPushSender,
    private val channelRouter: ThresholdChannelRouter,
    private val workerCount: Int = 4
) {

    private val log = LoggerFactory.getLogger(NotificationDispatcher::class.java)

    private val queue = Channel<AgentEvent.AlertFiredEvent>(Channel.UNLIMITED)

    private val jobs = mutableListOf<Job>()

    @Synchronized
    fun start(scope: CoroutineScope): NotificationDispatcher {
        if (jobs.isNotEmpty()) return this
        val collector = scope.launch {
            agentEvents.collect { event ->
                if (event is AgentEvent.AlertFiredEvent) {
                    queue.trySend(event)
                }
            }
        }
        collector.invokeOnCompletion { queue.close() }
        jobs += collector
        repeat(workerCount) {
            jobs += scope.launch(Dispatchers.IO) {
                for (event in queue) {
                    try {
                        handle(event)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.error("Unhandled error delivering alert {}", event.eventId, e)
                    }
                }
            }
        }
        return this
    }

    fun stop() {
        jobs.forEach { it.cancel() }
        jobs.clear()
        queue.close()
    }

    private suspend fun handle(event: AgentEvent.AlertFiredEvent) {
        val notification = runCatching { contextFactory.build(event) }
            .onFailure { log.warn("Failed to resolve alert routing context: {}", it.message) }
            .getOrNull() ?: return
        supervisorScope {
            launch {
                runCatching { webPushSender.send(notification) }
                    .onFailure { log.warn("Web push fan-out failed: {}", it.message) }
            }
            launch {
                runCatching { channelRouter.deliver(notification) }
                    .onFailure { log.warn("Webhook fan-out failed: {}", it.message) }
            }
        }
    }
}
