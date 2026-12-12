package io.craftpanel.master.notifications

import io.craftpanel.master.crypto.SecretCipher
import io.craftpanel.master.service.ConflictException
import io.craftpanel.master.service.EncryptedSettingValue
import io.craftpanel.master.service.NotFoundException
import io.craftpanel.master.service.UnprocessableException
import io.craftpanel.master.service.repo.NetworkRepository
import io.craftpanel.master.service.repo.NotificationChannelRepository
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.net.URI
import kotlin.uuid.Uuid

@Serializable
data class NotificationChannelResponse(
    val id: String,
    @SerialName("network_id") val networkId: String,
    val type: NotificationChannelType,
    val name: String,
    val url: String,
    @SerialName("has_secret") val hasSecret: Boolean,
    val config: NotificationChannelConfig,
    val enabled: Boolean,
    @SerialName("include_node_alerts") val includeNodeAlerts: Boolean,
    @SerialName("last_error") val lastError: String? = null,
    @SerialName("last_success_at") val lastSuccessAt: String? = null
)

@Serializable
data class NotificationChannelsResponse(val channels: List<NotificationChannelResponse>)

@Serializable
data class CreateNotificationChannelRequest(
    val type: NotificationChannelType,
    val name: String,
    val url: String? = null,
    /** Discord/Slack: the full webhook URL. Gotify/ntfy: an optional access token. Generic: an HMAC key. */
    val secret: String? = null,
    val config: NotificationChannelConfig = NotificationChannelConfig(),
    @SerialName("include_node_alerts") val includeNodeAlerts: Boolean = false
)

@Serializable
data class UpdateNotificationChannelRequest(
    val name: String? = null,
    val url: String? = null,
    /** Omit to keep the current secret; set to a non-blank value to replace it. */
    val secret: String? = null,
    @SerialName("clear_secret") val clearSecret: Boolean = false,
    val config: NotificationChannelConfig? = null,
    val enabled: Boolean? = null,
    @SerialName("include_node_alerts") val includeNodeAlerts: Boolean? = null
)

@Serializable
data class NotificationChannelTestResponse(val success: Boolean, val error: String? = null)

class NotificationChannelService(
    private val channelRepository: NotificationChannelRepository,
    private val networkRepository: NetworkRepository,
    private val cipher: SecretCipher,
    private val router: NetworkChannelRouter
) {

    fun list(networkId: Uuid): List<NotificationChannelResponse> = channelRepository.listByNetwork(networkId)
        .map { it.toResponse() }

    fun create(networkId: Uuid, req: CreateNotificationChannelRequest): NotificationChannelResponse {
        if (networkRepository.findById(networkId) == null) throw NotFoundException("Network not found")
        val name = normalizeName(req.name)
        if (channelRepository.listByNetwork(networkId).any { it.name.equals(name, ignoreCase = true) }) {
            throw ConflictException("A channel named '$name' already exists in this network")
        }
        val config = if (req.type == NotificationChannelType.NTFY) {
            req.config.copy(topic = normalizeTopic(req.config.topic ?: throw UnprocessableException("ntfy topic is required")))
        } else {
            req.config
        }
        val resolved = when (req.type) {
            NotificationChannelType.DISCORD, NotificationChannelType.SLACK -> {
                val fullUrl = requireSecret(req.secret, "Webhook URL")
                val url = webhookUrl(fullUrl)
                url to encryptSecret(fullUrl)
            }

            NotificationChannelType.GOTIFY -> {
                val url = validateUrl(req.url ?: throw UnprocessableException("Gotify server URL is required"))
                url to encryptOptional(req.secret)
            }

            NotificationChannelType.NTFY -> {
                val url = validateUrl(req.url?.takeIf { it.isNotBlank() } ?: "https://ntfy.sh")
                url to encryptOptional(req.secret)
            }

            NotificationChannelType.GENERIC -> {
                val url = validateUrl(req.url ?: throw UnprocessableException("Webhook URL is required"))
                url to encryptOptional(req.secret)
            }
        }
        return channelRepository.create(
            networkId = networkId,
            type = req.type,
            name = name,
            url = resolved.first,
            secretEncrypted = resolved.second,
            config = config,
            includeNodeAlerts = req.includeNodeAlerts
        )
            .toResponse()
    }

    fun update(networkId: Uuid, channelId: Uuid, req: UpdateNotificationChannelRequest): NotificationChannelResponse {
        val existing = requireOwnedChannel(networkId, channelId)
        val name = req.name?.let(::normalizeName) ?: existing.name
        val duplicate = channelRepository.listByNetwork(networkId)
            .any { it.id != channelId && it.name.equals(name, ignoreCase = true) }
        if (duplicate) throw ConflictException("A channel named '$name' already exists in this network")

        var url = if (existing.type == NotificationChannelType.DISCORD || existing.type == NotificationChannelType.SLACK) {
            existing.url
        } else {
            req.url?.let(::validateUrl) ?: existing.url
        }
        var secretEncrypted = if (req.clearSecret) null else existing.secretEncrypted
        if (!req.secret.isNullOrBlank()) {
            secretEncrypted = when (existing.type) {
                NotificationChannelType.DISCORD, NotificationChannelType.SLACK -> {
                    url = webhookUrl(req.secret)
                    encryptSecret(req.secret)
                }

                else -> encryptSecret(req.secret)
            }
        }
        if (existing.type == NotificationChannelType.DISCORD || existing.type == NotificationChannelType.SLACK) {
            if (secretEncrypted == null) throw UnprocessableException("Webhook URL is required")
        }

        val config = req.config ?: existing.config
        val normalizedConfig = if (existing.type == NotificationChannelType.NTFY) {
            config.copy(topic = normalizeTopic(config.topic ?: throw UnprocessableException("ntfy topic is required")))
        } else {
            config
        }

        return channelRepository.update(
            id = channelId,
            name = name,
            url = url,
            secretEncrypted = secretEncrypted,
            config = normalizedConfig,
            enabled = req.enabled ?: existing.enabled,
            includeNodeAlerts = req.includeNodeAlerts ?: existing.includeNodeAlerts
        )
            .toResponse()
    }

    fun delete(networkId: Uuid, channelId: Uuid) {
        requireOwnedChannel(networkId, channelId)
        channelRepository.delete(channelId)
    }

    suspend fun test(networkId: Uuid, channelId: Uuid): NotificationChannelTestResponse {
        val channel = requireOwnedChannel(networkId, channelId)
        val networkName = networkRepository.findById(networkId)?.name
        return when (val outcome = router.test(channel, networkName)) {
            DeliveryOutcome.Success -> NotificationChannelTestResponse(true)
            is DeliveryOutcome.Failure -> NotificationChannelTestResponse(false, outcome.message)
        }
    }

    private fun requireOwnedChannel(networkId: Uuid, channelId: Uuid): NotificationChannelRow {
        val channel = channelRepository.findById(channelId) ?: throw NotFoundException("Notification channel not found")
        if (channel.networkId != networkId) throw NotFoundException("Notification channel not found")
        return channel
    }

    private fun normalizeTopic(raw: String): String {
        val topic = raw.trim()
        if (topic.isEmpty()) throw UnprocessableException("ntfy topic is required")
        if (!topic.matches(Regex("[A-Za-z0-9_-]{1,64}"))) {
            throw UnprocessableException("ntfy topic may contain only letters, digits, '-' and '_' (max 64 characters)")
        }
        return topic
    }

    private fun normalizeName(raw: String): String {
        val name = raw.trim()
        if (name.isEmpty()) throw UnprocessableException("Channel name is required")
        if (name.length > 100) throw UnprocessableException("Channel name must be at most 100 characters")
        return name
    }

    private fun requireSecret(value: String?, label: String): String {
        if (value.isNullOrBlank()) throw UnprocessableException("$label is required")
        return value.trim()
    }

    private fun encryptOptional(secret: String?): String? = secret?.takeIf { it.isNotBlank() }?.let(::encryptSecret)

    private fun encryptSecret(secret: String): String = EncryptedSettingValue.encrypt(cipher, secret)

    /** Validates an absolute http(s) URL; self-hosted targets on a LAN are deliberately allowed. */
    fun validateUrl(raw: String): String {
        val value = raw.trim()
        if (value.isEmpty()) throw UnprocessableException("URL is required")
        if (value.length > 1024) throw UnprocessableException("URL must be at most 1024 characters")
        val uri = runCatching { URI(value) }.getOrNull() ?: throw UnprocessableException("Invalid URL")
        if (uri.scheme !in listOf("http", "https") || uri.host.isNullOrBlank()) {
            throw UnprocessableException("URL must be an absolute http(s) URL")
        }
        if (!uri.userInfo.isNullOrBlank()) {
            throw UnprocessableException("URL must not contain credentials; use the secret field instead")
        }
        return value
    }

    /** Discord/Slack webhook URLs carry the token, so only the origin is stored/returned in clear. */
    private fun webhookUrl(raw: String): String {
        val value = validateUrl(raw)
        val uri = URI(value)
        return "${uri.scheme}://${uri.host}"
    }
}

private fun NotificationChannelRow.toResponse() = NotificationChannelResponse(
    id = id.toString(),
    networkId = networkId.toString(),
    type = type,
    name = name,
    url = url,
    hasSecret = secretEncrypted != null,
    config = config,
    enabled = enabled,
    includeNodeAlerts = includeNodeAlerts,
    lastError = lastError,
    lastSuccessAt = lastSuccessAt
)
