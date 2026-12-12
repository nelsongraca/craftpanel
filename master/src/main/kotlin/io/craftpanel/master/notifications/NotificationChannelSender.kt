package io.craftpanel.master.notifications

import io.craftpanel.master.auth.ScopeType
import io.craftpanel.master.crypto.SecretCipher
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
class NotificationChannelSender(private val cipher: SecretCipher, private val json: Json, private val httpClient: HttpClient, private val retryDelaysMs: List<Long> = listOf(1_000, 4_000)) {

    private val log = LoggerFactory.getLogger(NotificationChannelSender::class.java)

    suspend fun send(channel: NotificationChannelRow, notification: AlertNotification): DeliveryOutcome = withContext(Dispatchers.IO) {
        val secret = channel.secretEncrypted?.let {
            runCatching { EncryptedSettingValue.decrypt(cipher, it) }.getOrNull()
        }
        if (channel.type == NotificationChannelType.NTFY && channel.config.topic.isNullOrBlank()) {
            return@withContext DeliveryOutcome.Failure("ntfy topic is not configured", retryable = false)
        }
        val effectiveUrl = when (channel.type) {
            // The Discord/Slack webhook URL itself is the credential, so it is stored encrypted.
            NotificationChannelType.DISCORD, NotificationChannelType.SLACK -> secret?.takeIf { it.isNotBlank() } ?: channel.url

            else -> channel.url
        }
        if (effectiveUrl.isBlank()) {
            return@withContext DeliveryOutcome.Failure("Channel URL is not configured", retryable = false)
        }
        val resolved = ResolvedChannel(
            id = channel.id,
            networkId = channel.networkId,
            type = channel.type,
            name = channel.name,
            url = effectiveUrl,
            secret = secret,
            config = channel.config
        )
        execute(channel, ChannelPayloads.build(resolved, notification, json))
    }

    suspend fun test(channel: NotificationChannelRow, networkName: String?): DeliveryOutcome {
        val now = Clock.System.now()
            .toString()
        val notification = AlertNotification(
            eventId = "test-${Uuid.random()}",
            thresholdId = "test",
            scope = ScopeType.SERVER,
            scopeId = Uuid.random(),
            scopeLabel = "SERVER",
            targetName = channel.name,
            networkId = channel.networkId,
            networkName = networkName,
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
