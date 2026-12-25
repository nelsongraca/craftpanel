package io.craftpanel.master.notifications

import io.craftpanel.master.auth.AccessResolver
import io.craftpanel.master.auth.Permission
import io.craftpanel.master.auth.ScopeType
import io.craftpanel.master.service.repo.PushSubscriptionRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import nl.martijndwars.webpush.Notification
import nl.martijndwars.webpush.PushService
import nl.martijndwars.webpush.Urgency
import org.slf4j.LoggerFactory
import kotlin.uuid.Uuid

/** Abstraction over the actual push HTTP call so delivery/fan-out is unit-testable. */
interface PushTransport {

    /**
     * Sends [payload] to a subscription. [urgent] maps to the Web Push urgency hint (fired alerts
     * are HIGH, resolutions LOW).
     */
    suspend fun send(endpoint: String, p256dh: String, auth: String, payload: String, urgent: Boolean): DeliveryOutcome
}

class WebPushTransport(private val keyProvider: VapidKeyProvider) : PushTransport {

    private val log = LoggerFactory.getLogger(WebPushTransport::class.java)

    @Volatile
    private var cached: Pair<String, PushService>? = null

    override suspend fun send(endpoint: String, p256dh: String, auth: String, payload: String, urgent: Boolean): DeliveryOutcome = withContext(Dispatchers.IO) {
        val keys = keyProvider.keys()
        val pushService = cached?.takeIf { it.first == keys.publicKey }?.second ?: runCatching {
            WebPushCrypto.ensureProvider()
            PushService(keys.publicKey, keys.privateKey, keys.subject)
        }.getOrElse { error ->
            log.error("Failed to build the push service: {}", error.message)
            return@withContext DeliveryOutcome.Failure("Push service unavailable", retryable = false)
        }.also { cached = keys.publicKey to it }

        val status = try {
            val notification = Notification.builder()
                .endpoint(endpoint)
                .userPublicKey(p256dh)
                .userAuth(auth)
                .payload(payload)
                .ttl(3600)
                .urgency(if (urgent) Urgency.HIGH else Urgency.LOW)
                .build()
            withTimeout(20_000) {
                // The library's send() is blocking; interrupt the worker thread if the timeout fires.
                runInterruptible { pushService.send(notification).statusLine.statusCode }
            }
        } catch (e: TimeoutCancellationException) {
            log.warn("Push delivery timed out ({})", endpoint.substringBefore('?'))
            return@withContext DeliveryOutcome.Failure("Push service timed out", retryable = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("Push delivery failed ({}): {}", endpoint.substringBefore('?'), e.message)
            return@withContext DeliveryOutcome.Failure(e.message ?: "Push delivery failed", retryable = true)
        }

        when {
            status in 200..299 -> DeliveryOutcome.Success
            status == 404 || status == 410 -> DeliveryOutcome.Failure("Subscription expired", retryable = false, gone = true)
            status == 429 -> DeliveryOutcome.Failure("Push service rate limited", retryable = true)
            status >= 500 -> DeliveryOutcome.Failure("Push service error $status", retryable = true)
            else -> DeliveryOutcome.Failure("Push rejected ($status)", retryable = false)
        }
    }
}

@Serializable
private data class WebPushPayload(val title: String, val body: String, val url: String, val tag: String, val state: String, val eventId: String)

/** Fans a fired/resolved alert out to every subscribed device whose user may see it. */
class WebPushSender(
    private val subscriptionRepository: PushSubscriptionRepository,
    private val audienceResolver: AlertAudienceResolver,
    private val transport: PushTransport,
    private val accessResolver: AccessResolver,
    private val json: Json = Json { encodeDefaults = true }
) {

    private val log = LoggerFactory.getLogger(WebPushSender::class.java)

    private val concurrency = Semaphore(8)

    suspend fun send(notification: AlertNotification) {
        val recipients = audienceResolver.resolve(notification)
        if (recipients.isEmpty()) return
        supervisorScope {
            for (subscription in recipients) {
                launch(Dispatchers.IO) {
                    concurrency.withPermit {
                        deliver(subscription, notification, urgent = !notification.resolved)
                    }
                }
            }
        }
    }

    private suspend fun deliver(subscription: PushSubscriptionRow, notification: AlertNotification, urgent: Boolean) {
        val payload = json.encodeToString(WebPushPayload.serializer(), payloadFor(notification, subscription.userId))
        val outcome = transport.send(subscription.endpoint, subscription.p256dh, subscription.auth, payload, urgent)
        when (outcome) {
            DeliveryOutcome.Success -> subscriptionRepository.recordSuccess(subscription.endpoint)

            is DeliveryOutcome.Failure -> {
                if (outcome.gone) {
                    subscriptionRepository.deleteByEndpoint(subscription.endpoint)
                } else {
                    subscriptionRepository.recordFailure(subscription.endpoint)
                    log.warn("Web push to user {} failed: {}", subscription.userId, outcome.message)
                }
            }
        }
    }

    private fun payloadFor(notification: AlertNotification, userId: Uuid): WebPushPayload {
        val title = if (notification.resolved) {
            "Resolved: ${notification.targetName}"
        } else {
            "Alert: ${notification.targetName}"
        }
        return WebPushPayload(
            title = title,
            body = notification.message,
            url = clickThroughUrl(notification, userId),
            tag = "alert-${notification.eventId}",
            state = if (notification.resolved) "resolved" else "fired",
            eventId = notification.eventId
        )
    }

    /** Alert access does not imply page access; fall back to the alert list when the page would 403. */
    private fun clickThroughUrl(notification: AlertNotification, userId: Uuid): String = when (notification.scope) {
        ScopeType.SERVER -> if (accessResolver.hasPermission(userId, Permission.SERVER_VIEW, notification.scopeId, notification.networkId)) {
            notification.urlPath
        } else {
            "/alerts"
        }

        ScopeType.NODE -> if (accessResolver.hasPermission(userId, Permission.SYSTEM_NODES)) notification.urlPath else "/alerts"

        else -> "/alerts"
    }
}
