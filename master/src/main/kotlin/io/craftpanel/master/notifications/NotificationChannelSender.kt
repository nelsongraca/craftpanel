package io.craftpanel.master.notifications

import io.craftpanel.master.auth.ScopeType
import io.craftpanel.master.crypto.SecretCipher
import io.craftpanel.master.notifications.providers.ChannelProviders
import io.craftpanel.master.notifications.providers.ResolvedChannelResult
import io.craftpanel.master.service.EncryptedSettingValue
import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import kotlin.time.Clock
import kotlin.uuid.Uuid

/**
 * Sends one formatted request to one channel. Retries only on transient failures (timeouts, 429,
 * 5xx) with linear backoff, honouring a bounded `Retry-After`. Secrets are decrypted per send and
 * never logged.
 */
class NotificationChannelSender(
    private val cipher: SecretCipher,
    private val json: Json,
    private val httpClient: HttpClient,
    private val retryDelaysMs: List<Long> = listOf(1_000, 4_000),
    private val providers: ChannelProviders = ChannelProviders()
) {

    private val log = LoggerFactory.getLogger(NotificationChannelSender::class.java)

    suspend fun send(channel: NotificationChannelRow, notification: AlertNotification): DeliveryOutcome = withContext(Dispatchers.IO) {
        val secret = channel.secretEncrypted?.let {
            runCatching { EncryptedSettingValue.decrypt(cipher, it) }.getOrNull()
        }
        val provider = providers.providerFor(channel.type)
        val resolved = when (val result = provider.resolve(channel, secret)) {
            is ResolvedChannelResult.Unusable -> return@withContext DeliveryOutcome.Failure(result.message, retryable = false)
            is ResolvedChannelResult.Ready -> result.channel
        }
        execute(channel, provider.buildRequest(resolved, notification, json))
    }

    suspend fun test(channel: NotificationChannelRow): DeliveryOutcome {
        val now = Clock.System.now()
            .toString()
        val notification = AlertNotification(
            eventId = "test-${Uuid.random()}",
            thresholdId = "test",
            scope = ScopeType.SERVER,
            scopeId = Uuid.random(),
            scopeLabel = "SERVER",
            targetName = channel.name,
            networkId = null,
            networkName = null,
            metric = "test",
            message = "This is a test notification from CraftPanel (${channel.type.name.lowercase()}).",
            firedAt = now,
            resolvedAt = null,
            urlPath = "/alerts"
        )
        return send(channel, notification)
    }

    private suspend fun execute(channel: NotificationChannelRow, request: HttpNotificationRequest): DeliveryOutcome {
        var lastFailure: DeliveryOutcome.Failure? = null
        val attempts = retryDelaysMs.size + 1
        for (attempt in 0 until attempts) {
            val outcome = attempt(channel, request)
            if (outcome is DeliveryOutcome.Success) return outcome
            if (outcome !is DeliveryOutcome.Failure) return outcome
            if (!outcome.retryable) return outcome
            lastFailure = outcome
            if (attempt < attempts - 1) {
                delay(outcome.retryAfterMs ?: retryDelaysMs[attempt])
            }
        }
        return lastFailure ?: DeliveryOutcome.Failure("Delivery failed")
    }

    private suspend fun attempt(channel: NotificationChannelRow, request: HttpNotificationRequest): DeliveryOutcome = try {
        val response = httpClient.post(request.url) {
            request.headers.forEach { (name, value) -> header(name, value) }
            contentType(ContentType.parse(request.contentType))
            setBody(request.body)
        }
        val status = response.status.value
        when {
            status in 200..299 -> DeliveryOutcome.Success

            status == 429 -> DeliveryOutcome.Failure(
                "Rate limited by ${channel.type.name.lowercase()}",
                retryable = true,
                retryAfterMs = retryAfterMs(response)
            )

            status >= 500 -> DeliveryOutcome.Failure("Remote error $status", retryable = true)

            else -> DeliveryOutcome.Failure("Rejected with status $status: ${response.bodyAsText().take(300)}", retryable = false)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("Notification channel {} ({}) request failed: {}", channel.id, channel.type, e.message)
        DeliveryOutcome.Failure(e.message ?: "Request failed", retryable = true)
    }

    private fun retryAfterMs(response: HttpResponse): Long? = response.headers[HttpHeaders.RetryAfter]
        ?.toLongOrNull()
        ?.let { (it * 1000).coerceIn(1_000, 30_000) }
}
