package io.craftpanel.master.notifications

import io.craftpanel.master.auth.AlertAccessResolver
import io.craftpanel.master.auth.NotificationChannelAccessResolver
import io.craftpanel.master.auth.ScopeType
import io.craftpanel.master.crypto.SecretCipher
import io.craftpanel.master.service.ConflictException
import io.craftpanel.master.service.EncryptedSettingValue
import io.craftpanel.master.service.ForbiddenException
import io.craftpanel.master.service.NotFoundException
import io.craftpanel.master.service.UnprocessableException
import io.craftpanel.master.service.repo.NetworkRepository
import io.craftpanel.master.service.repo.NodeRepository
import io.craftpanel.master.service.repo.NotificationChannelRepository
import io.craftpanel.master.service.repo.ServerRepository
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.net.URI
import kotlin.uuid.Uuid

@Serializable
data class NotificationChannelScopeRequest(val type: NotificationChannelScopeType, val id: String? = null)

@Serializable
data class NotificationChannelScopeResponse(val type: NotificationChannelScopeType, val id: String? = null, val name: String)

@Serializable
data class NotificationChannelResponse(
    val id: String,
    val type: NotificationChannelType,
    val name: String,
    val url: String,
    @SerialName("has_secret") val hasSecret: Boolean,
    val config: NotificationChannelConfig,
    val enabled: Boolean,
    val scopes: List<NotificationChannelScopeResponse>,
    @SerialName("can_manage") val canManage: Boolean,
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
    val scopes: List<NotificationChannelScopeRequest> = emptyList()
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
    val scopes: List<NotificationChannelScopeRequest>? = null
)

@Serializable
data class NotificationChannelTestResponse(val success: Boolean, val error: String? = null)

/** Minimal channel shape for the threshold “notify channels” picker. */
@Serializable
data class NotificationChannelAttachableResponse(val id: String, val type: NotificationChannelType, val name: String)

@Serializable
data class NotificationChannelAttachablesResponse(val channels: List<NotificationChannelAttachableResponse>)

@Serializable
data class NotificationChannelScopeOption(val type: NotificationChannelScopeType, val id: String? = null, val name: String)

@Serializable
data class NotificationChannelScopesResponse(
    @SerialName("all_servers") val allServers: Boolean,
    val networks: List<NotificationChannelScopeOption>,
    val servers: List<NotificationChannelScopeOption>,
    @SerialName("all_nodes") val allNodes: Boolean,
    val nodes: List<NotificationChannelScopeOption>
)

class NotificationChannelService(
    private val channelRepository: NotificationChannelRepository,
    private val networkRepository: NetworkRepository,
    private val serverRepository: ServerRepository,
    private val nodeRepository: NodeRepository,
    private val cipher: SecretCipher,
    private val router: ThresholdChannelRouter
) {

    fun listManageable(userId: Uuid): List<NotificationChannelResponse> {
        val access = NotificationChannelAccessResolver.resolve(userId)
        return channelRepository.listAll()
            .filter { access.canManage(it.scopes) }
            .map { it.toResponse(access) }
    }

    fun listScopes(userId: Uuid): NotificationChannelScopesResponse {
        val access = NotificationChannelAccessResolver.resolve(userId)
        val networks = if (access.allServers) networkRepository.listAll() else networkRepository.listByIds(access.networkIds.toList())
        val servers = if (access.allServers) {
            serverRepository.listAll()
        } else {
            serverRepository.listByVisibility(access.networkIds.toList(), access.serverIds.toList())
        }
        val nodes = if (access.nodeNotifications) nodeRepository.listAll() else emptyList()
        return NotificationChannelScopesResponse(
            allServers = access.allServers,
            networks = networks
                .map { NotificationChannelScopeOption(NotificationChannelScopeType.NETWORK, it.id.toString(), it.name) }
                .sortedBy { it.name.lowercase() },
            servers = servers
                .map { NotificationChannelScopeOption(NotificationChannelScopeType.SERVER, it.id.toString(), it.displayName.ifBlank { it.name }) }
                .sortedBy { it.name.lowercase() },
            allNodes = access.nodeNotifications,
            nodes = nodes
                .map { NotificationChannelScopeOption(NotificationChannelScopeType.NODE, it.id.toString(), it.displayName.ifBlank { it.hostname }) }
                .sortedBy { it.name.lowercase() }
        )
    }

    fun listAttachable(userId: Uuid, scopeType: ScopeType, scopeId: Uuid): List<NotificationChannelAttachableResponse> {
        val server = if (scopeType == ScopeType.SERVER) {
            val row = serverRepository.findById(scopeId) ?: throw NotFoundException("Server not found")
            if (!AlertAccessResolver.resolve(userId).canManageServer(scopeId)) {
                throw ForbiddenException("Insufficient alert permissions for this server")
            }
            row
        } else {
            if (!AlertAccessResolver.resolve(userId).nodeAlerts) {
                throw ForbiddenException("Insufficient alert permissions for node alerts")
            }
            null
        }
        return channelRepository.listEnabledAttachable(scopeType, scopeId, server?.networkId)
            .map { NotificationChannelAttachableResponse(it.id.toString(), it.type, it.name) }
    }

    fun create(userId: Uuid, req: CreateNotificationChannelRequest): NotificationChannelResponse {
        val access = NotificationChannelAccessResolver.resolve(userId)
        val scopes = validateScopes(access, req.scopes)
        val name = normalizeName(req.name)
        if (channelRepository.listAll().any { it.name.equals(name, ignoreCase = true) }) {
            throw ConflictException("A channel named '$name' already exists")
        }
        val config = normalizeConfig(req.type, req.config)
        val resolved = resolveProvider(req.type, req.url, req.secret)
        return channelRepository.create(
            type = req.type,
            name = name,
            url = resolved.first,
            secretEncrypted = resolved.second,
            config = config,
            enabled = true,
            scopes = scopes
        )
            .toResponse(access)
    }

    fun update(userId: Uuid, channelId: Uuid, req: UpdateNotificationChannelRequest): NotificationChannelResponse {
        val access = NotificationChannelAccessResolver.resolve(userId)
        val existing = channelRepository.findById(channelId) ?: throw NotFoundException("Notification channel not found")
        if (!access.canManage(existing.scopes)) throw ForbiddenException("Insufficient notification permissions for this channel")

        val name = req.name?.let(::normalizeName) ?: existing.name
        if (channelRepository.listAll().any { it.id != channelId && it.name.equals(name, ignoreCase = true) }) {
            throw ConflictException("A channel named '$name' already exists")
        }
        val scopes = req.scopes?.let { validateScopes(access, it) } ?: existing.scopes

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
        if ((existing.type == NotificationChannelType.DISCORD || existing.type == NotificationChannelType.SLACK) && secretEncrypted == null) {
            throw UnprocessableException("Webhook URL is required")
        }
        val config = normalizeConfig(existing.type, req.config ?: existing.config)

        return channelRepository.update(
            id = channelId,
            name = name,
            url = url,
            secretEncrypted = secretEncrypted,
            config = config,
            enabled = req.enabled ?: existing.enabled,
            scopes = scopes
        )
            .toResponse(access)
    }

    fun delete(userId: Uuid, channelId: Uuid) {
        val access = NotificationChannelAccessResolver.resolve(userId)
        val existing = channelRepository.findById(channelId) ?: throw NotFoundException("Notification channel not found")
        if (!access.canManage(existing.scopes)) throw ForbiddenException("Insufficient notification permissions for this channel")
        channelRepository.delete(channelId)
    }

    suspend fun test(userId: Uuid, channelId: Uuid): NotificationChannelTestResponse {
        val access = NotificationChannelAccessResolver.resolve(userId)
        val channel = channelRepository.findById(channelId) ?: throw NotFoundException("Notification channel not found")
        if (!access.canManage(channel.scopes)) throw ForbiddenException("Insufficient notification permissions for this channel")
        return when (val outcome = router.test(channel)) {
            DeliveryOutcome.Success -> NotificationChannelTestResponse(true)
            is DeliveryOutcome.Failure -> NotificationChannelTestResponse(false, outcome.message)
        }
    }

    private fun validateScopes(access: NotificationChannelAccessResolver.ChannelAccess, raw: List<NotificationChannelScopeRequest>): List<NotificationChannelScope> {
        if (raw.isEmpty()) throw UnprocessableException("At least one scope is required")
        val scopes = raw.map { request ->
            val id = request.id?.let { runCatching { Uuid.parse(it) }.getOrNull() ?: throw UnprocessableException("Invalid scope id") }
            NotificationChannelScope(request.type, id)
        }
        if (scopes.distinctBy { it.type to it.id }.size != scopes.size) {
            throw UnprocessableException("Duplicate channel scopes are not allowed")
        }
        if (scopes.any { it.type == NotificationChannelScopeType.ALL_SERVERS } &&
            scopes.any { it.type == NotificationChannelScopeType.NETWORK || it.type == NotificationChannelScopeType.SERVER }
        ) {
            throw UnprocessableException("'All servers' cannot be combined with specific networks or servers")
        }
        if (scopes.any { it.type == NotificationChannelScopeType.ALL_NODES } &&
            scopes.any { it.type == NotificationChannelScopeType.NODE }
        ) {
            throw UnprocessableException("'All nodes' cannot be combined with specific nodes")
        }
        if (!access.canManage(scopes)) throw ForbiddenException("Insufficient notification permissions for these scopes")

        scopes.forEach { scope ->
            when (scope.type) {
                NotificationChannelScopeType.ALL_SERVERS, NotificationChannelScopeType.ALL_NODES -> {
                    if (scope.id != null) throw UnprocessableException("'${scope.type.name}' does not take a scope id")
                }

                NotificationChannelScopeType.NETWORK -> {
                    if (scope.id == null || networkRepository.findById(scope.id) == null) {
                        throw UnprocessableException("Network not found")
                    }
                }

                NotificationChannelScopeType.SERVER -> {
                    if (scope.id == null || serverRepository.findById(scope.id) == null) {
                        throw UnprocessableException("Server not found")
                    }
                }

                NotificationChannelScopeType.NODE -> {
                    if (scope.id == null || nodeRepository.findById(scope.id) == null) {
                        throw UnprocessableException("Node not found")
                    }
                }
            }
        }
        return scopes
    }

    private fun normalizeConfig(type: NotificationChannelType, config: NotificationChannelConfig): NotificationChannelConfig = if (type == NotificationChannelType.NTFY) {
        config.copy(topic = normalizeTopic(config.topic ?: throw UnprocessableException("ntfy topic is required")))
    } else {
        config
    }

    private fun resolveProvider(type: NotificationChannelType, url: String?, secret: String?): Pair<String, String?> = when (type) {
        NotificationChannelType.DISCORD, NotificationChannelType.SLACK -> {
            val fullUrl = requireSecret(secret, "Webhook URL")
            webhookUrl(fullUrl) to encryptSecret(fullUrl)
        }

        NotificationChannelType.GOTIFY -> {
            validateUrl(url ?: throw UnprocessableException("Gotify server URL is required")) to encryptOptional(secret)
        }

        NotificationChannelType.NTFY -> {
            validateUrl(url?.takeIf { it.isNotBlank() } ?: "https://ntfy.sh") to encryptOptional(secret)
        }

        NotificationChannelType.GENERIC -> {
            validateUrl(url ?: throw UnprocessableException("Webhook URL is required")) to encryptOptional(secret)
        }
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

    private fun NotificationChannelRow.toResponse(access: NotificationChannelAccessResolver.ChannelAccess): NotificationChannelResponse {
        val networkIds = scopes.mapNotNull { if (it.type == NotificationChannelScopeType.NETWORK) it.id else null }
        val serverIds = scopes.mapNotNull { if (it.type == NotificationChannelScopeType.SERVER) it.id else null }
        val nodeIds = scopes.mapNotNull { if (it.type == NotificationChannelScopeType.NODE) it.id else null }
        val networks = if (networkIds.isEmpty()) {
            emptyMap()
        } else {
            networkRepository.listByIds(networkIds)
                .associate { it.id to it.name }
        }
        val servers = if (serverIds.isEmpty()) {
            emptyMap()
        } else {
            serverRepository.listIds(serverIds)
                .associate { it.id to it.displayName.ifBlank { it.name } }
        }
        val nodes = if (nodeIds.isEmpty()) {
            emptyMap()
        } else {
            nodeRepository.listByIds(nodeIds)
                .associate { it.id to it.displayName.ifBlank { it.hostname } }
        }
        return NotificationChannelResponse(
            id = id.toString(),
            type = type,
            name = name,
            url = url,
            hasSecret = secretEncrypted != null,
            config = config,
            enabled = enabled,
            scopes = scopes.map { scope ->
                NotificationChannelScopeResponse(
                    type = scope.type,
                    id = scope.id?.toString(),
                    name = when (scope.type) {
                        NotificationChannelScopeType.ALL_SERVERS -> "All servers"
                        NotificationChannelScopeType.ALL_NODES -> "All nodes"
                        NotificationChannelScopeType.NETWORK -> networks[scope.id] ?: "Unknown network"
                        NotificationChannelScopeType.SERVER -> servers[scope.id] ?: "Unknown server"
                        NotificationChannelScopeType.NODE -> nodes[scope.id] ?: "Unknown node"
                    }
                )
            },
            canManage = access.canManage(scopes),
            lastError = lastError,
            lastSuccessAt = lastSuccessAt
        )
    }
}
