package io.craftpanel.master.notifications

import io.craftpanel.master.auth.AccessResolver
import io.craftpanel.master.auth.ChannelAccess
import io.craftpanel.master.auth.NotificationChannelAccessResolver
import io.craftpanel.master.auth.Permission
import io.craftpanel.master.auth.ScopeType
import io.craftpanel.master.auth.alertAccess
import io.craftpanel.master.auth.channelAccess
import io.craftpanel.master.crypto.SecretCipher
import io.craftpanel.master.notifications.providers.ChannelInput
import io.craftpanel.master.notifications.providers.ChannelProviders
import io.craftpanel.master.notifications.providers.SecretDirective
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
    private val router: ThresholdChannelRouter,
    private val accessResolver: AccessResolver,
    private val channelAccessResolver: NotificationChannelAccessResolver = NotificationChannelAccessResolver(accessResolver),
    private val providers: ChannelProviders = ChannelProviders()
) {

    fun listManageable(userId: Uuid): List<NotificationChannelResponse> {
        val access = accessResolver.channelAccess(userId)
        return channelRepository.listAll()
            .filter { access.canManage(it.scopes) }
            .map { it.toResponse(access) }
    }

    fun listScopes(userId: Uuid): NotificationChannelScopesResponse {
        val targets = accessResolver.visibleTargets(userId, Permission.SERVER_NOTIFICATIONS, Permission.NODE_NOTIFICATIONS)
        val networks = if (targets.allServers) {
            networkRepository.listAll()
        } else if (targets.networkIds.isNotEmpty()) {
            networkRepository.listByIds(targets.networkIds.toList())
        } else {
            emptyList()
        }
        val servers = if (targets.allServers) {
            serverRepository.listAll()
        } else if (targets.serverIds.isNotEmpty()) {
            serverRepository.listIds(targets.serverIds.toList())
        } else {
            emptyList()
        }
        val nodes = if (targets.allNodes) nodeRepository.listAll() else emptyList()
        return NotificationChannelScopesResponse(
            allServers = targets.allServers,
            networks = networks
                .map { NotificationChannelScopeOption(NotificationChannelScopeType.NETWORK, it.id.toString(), it.name) }
                .sortedBy { it.name.lowercase() },
            servers = servers
                .map { NotificationChannelScopeOption(NotificationChannelScopeType.SERVER, it.id.toString(), it.displayName.ifBlank { it.name }) }
                .sortedBy { it.name.lowercase() },
            allNodes = targets.allNodes,
            nodes = nodes
                .map { NotificationChannelScopeOption(NotificationChannelScopeType.NODE, it.id.toString(), it.displayName.ifBlank { it.hostname }) }
                .sortedBy { it.name.lowercase() }
        )
    }

    fun listAttachable(userId: Uuid, scopeType: ScopeType, scopeId: Uuid): List<NotificationChannelAttachableResponse> {
        val server = if (scopeType == ScopeType.SERVER) {
            val row = serverRepository.findById(scopeId) ?: throw NotFoundException("Server not found")
            if (!accessResolver.alertAccess(userId).canManageServer(scopeId)) {
                throw ForbiddenException("Insufficient alert permissions for this server")
            }
            row
        } else {
            if (!accessResolver.alertAccess(userId).nodeAlerts) {
                throw ForbiddenException("Insufficient alert permissions for node alerts")
            }
            null
        }
        val channelAccess = channelAccessResolver.resolve(userId)
        return channelRepository.listEnabledAttachable(scopeType, scopeId, server?.networkId)
            .filter { channelAccess.canManage(it.scopes) }
            .map { NotificationChannelAttachableResponse(it.id.toString(), it.type, it.name) }
    }

    fun create(userId: Uuid, req: CreateNotificationChannelRequest): NotificationChannelResponse {
        val access = accessResolver.channelAccess(userId)
        val scopes = validateScopes(access, req.scopes)
        val name = normalizeName(req.name)
        if (channelRepository.listAll().any { it.name.equals(name, ignoreCase = true) }) {
            throw ConflictException("A channel named '$name' already exists")
        }
        val prepared = providers.providerFor(req.type).prepare(
            existing = null,
            input = ChannelInput(url = req.url, secret = req.secret, config = req.config)
        )
        return channelRepository.create(
            type = req.type,
            name = name,
            url = prepared.url,
            secretEncrypted = applySecret(prepared.secret, existingEncrypted = null),
            config = prepared.config,
            enabled = true,
            scopes = scopes
        )
            .toResponse(access)
    }

    fun update(userId: Uuid, channelId: Uuid, req: UpdateNotificationChannelRequest): NotificationChannelResponse {
        val access = accessResolver.channelAccess(userId)
        val existing = channelRepository.findById(channelId) ?: throw NotFoundException("Notification channel not found")
        if (!access.canManage(existing.scopes)) throw ForbiddenException("Insufficient notification permissions for this channel")

        val name = req.name?.let(::normalizeName) ?: existing.name
        if (channelRepository.listAll().any { it.id != channelId && it.name.equals(name, ignoreCase = true) }) {
            throw ConflictException("A channel named '$name' already exists")
        }
        val scopes = req.scopes?.let { validateScopes(access, it) } ?: existing.scopes

        val prepared = providers.providerFor(existing.type).prepare(
            existing = existing,
            input = ChannelInput(
                url = req.url,
                secret = req.secret,
                clearSecret = req.clearSecret,
                config = req.config ?: existing.config
            )
        )

        return channelRepository.update(
            id = channelId,
            name = name,
            url = prepared.url,
            secretEncrypted = applySecret(prepared.secret, existingEncrypted = existing.secretEncrypted),
            config = prepared.config,
            enabled = req.enabled ?: existing.enabled,
            scopes = scopes
        )
            .toResponse(access)
    }

    fun delete(userId: Uuid, channelId: Uuid) {
        val access = accessResolver.channelAccess(userId)
        val existing = channelRepository.findById(channelId) ?: throw NotFoundException("Notification channel not found")
        if (!access.canManage(existing.scopes)) throw ForbiddenException("Insufficient notification permissions for this channel")
        channelRepository.delete(channelId)
    }

    suspend fun test(userId: Uuid, channelId: Uuid): NotificationChannelTestResponse {
        val access = accessResolver.channelAccess(userId)
        val channel = channelRepository.findById(channelId) ?: throw NotFoundException("Notification channel not found")
        if (!access.canManage(channel.scopes)) throw ForbiddenException("Insufficient notification permissions for this channel")
        return when (val outcome = router.test(channel)) {
            DeliveryOutcome.Success -> NotificationChannelTestResponse(true)
            is DeliveryOutcome.Failure -> NotificationChannelTestResponse(false, outcome.message)
        }
    }

    private fun validateScopes(access: ChannelAccess, raw: List<NotificationChannelScopeRequest>): List<NotificationChannelScope> {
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

    private fun applySecret(directive: SecretDirective, existingEncrypted: String?): String? = when (directive) {
        SecretDirective.KeepExisting -> existingEncrypted
        SecretDirective.Clear -> null
        is SecretDirective.Set -> encryptSecret(directive.plaintext)
    }

    private fun normalizeName(raw: String): String {
        val name = raw.trim()
        if (name.isEmpty()) throw UnprocessableException("Channel name is required")
        if (name.length > 100) throw UnprocessableException("Channel name must be at most 100 characters")
        return name
    }

    private fun encryptSecret(secret: String): String = EncryptedSettingValue.encrypt(cipher, secret)

    private fun NotificationChannelRow.toResponse(access: ChannelAccess): NotificationChannelResponse {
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
