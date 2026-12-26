package io.craftpanel.master.service

import io.craftpanel.master.auth.AccessResolver
import io.craftpanel.master.auth.AlertAccess
import io.craftpanel.master.auth.NotificationChannelAccessResolver
import io.craftpanel.master.auth.Permission
import io.craftpanel.master.auth.ScopeType
import io.craftpanel.master.auth.alertAccess
import io.craftpanel.master.notifications.ChannelTarget
import io.craftpanel.master.notifications.NotificationChannelScopeMatcher
import io.craftpanel.master.notifications.NotificationChannelType
import io.craftpanel.master.service.repo.*
import io.craftpanel.master.service.repo.impl.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.uuid.Uuid

@Serializable
data class AlertThresholdChannelResponse(val id: String, val name: String, val type: NotificationChannelType)

@Serializable
data class AlertThresholdResponse(
    val id: String,
    @SerialName("scope_type") val scopeType: ScopeType,
    @SerialName("scope_id") val scopeId: String,
    @SerialName("scope_name") val scopeName: String?,
    @SerialName("can_manage") val canManage: Boolean,
    val metric: String,
    @SerialName("threshold_value") val thresholdValue: Double? = null,
    @SerialName("threshold_state") val thresholdState: String? = null,
    @SerialName("created_at") val createdAt: String,
    val channels: List<AlertThresholdChannelResponse>
)

@Serializable
data class AlertEventResponse(
    val id: String,
    @SerialName("threshold_id") val thresholdId: String,
    val message: String,
    @SerialName("fired_at") val firedAt: String,
    @SerialName("resolved_at") val resolvedAt: String? = null
)

@Serializable
data class CreateAlertThresholdRequest(
    @SerialName("scope_type") val scopeType: ScopeType,
    @SerialName("scope_id") val scopeId: String,
    val metric: String,
    @SerialName("threshold_value") val thresholdValue: Double? = null,
    @SerialName("threshold_state") val thresholdState: String? = null,
    @SerialName("channel_ids") val channelIds: List<String>? = null
)

@Serializable
data class UpdateAlertThresholdChannelsRequest(@SerialName("channel_ids") val channelIds: List<String>? = null)

@Serializable
data class UpdateAlertThresholdRequest(
    val metric: String,
    @SerialName("threshold_value") val thresholdValue: Double? = null,
    @SerialName("threshold_state") val thresholdState: String? = null,
    @SerialName("channel_ids") val channelIds: List<String>? = null
)

@Serializable
data class AlertScopeNode(val id: String, @SerialName("display_name") val displayName: String)

@Serializable
data class AlertScopeServer(val id: String, @SerialName("display_name") val displayName: String, @SerialName("network_id") val networkId: String? = null)

/** The scopes the caller may create thresholds in. Empty lists mean "nothing to manage". */
@Serializable
data class AlertScopeTargetsResponse(val nodes: List<AlertScopeNode>, val servers: List<AlertScopeServer>)

class AlertService(
    private val alertRepository: AlertRepository,
    private val nodeRepository: NodeRepository,
    private val serverRepository: ServerRepository,
    private val channelRepository: NotificationChannelRepository,
    private val thresholdChannelRepository: AlertThresholdChannelRepository,
    private val accessResolver: AccessResolver,
    private val channelAccessResolver: NotificationChannelAccessResolver = NotificationChannelAccessResolver(accessResolver)
) {

    fun listThresholds(userId: Uuid, scopeType: String?, scopeId: Uuid?): List<AlertThresholdResponse> {
        val access = access(userId)
        val rows = alertRepository.listThresholds(scopeType, scopeId)
            .filter { access.canRead(it.scopeType, it.scopeId) }
        val nodeNames = namesForNodes(rows)
        val serverNames = namesForServers(rows)
        val channels = channelsByThreshold(rows.map { it.id })
        return rows.map { row ->
            row.toResponse(
                scopeName = scopeName(row.scopeType, row.scopeId, nodeNames, serverNames),
                canManage = access.canRead(row.scopeType, row.scopeId),
                channels = channels[row.id].orEmpty()
            )
        }
    }

    fun createThreshold(userId: Uuid, req: CreateAlertThresholdRequest): AlertThresholdResponse {
        if ((req.thresholdValue == null) == (req.thresholdState == null)) {
            throw UnprocessableException("Exactly one of threshold_value or threshold_state must be provided")
        }
        if (req.scopeType != ScopeType.NODE && req.scopeType != ScopeType.SERVER) {
            throw UnprocessableException("scope_type must be NODE or SERVER")
        }
        val scopeKotlinId = runCatching { Uuid.parse(req.scopeId) }.getOrNull()
            ?: throw UnprocessableException("Invalid scope_id")
        val access = access(userId)
        val allowed = when (req.scopeType) {
            ScopeType.NODE -> access.nodeAlerts
            ScopeType.SERVER -> access.canManageServer(scopeKotlinId)
        }
        if (!allowed) throw ForbiddenException("Insufficient alert permissions for this scope")

        val scopeExists = when (req.scopeType) {
            ScopeType.NODE -> nodeRepository.findById(scopeKotlinId) != null
            ScopeType.SERVER -> serverRepository.findById(scopeKotlinId) != null
        }
        if (!scopeExists) throw UnprocessableException("scope_id does not reference an existing ${req.scopeType.name.lowercase()}")

        val channelIds = parseChannelIds(req.channelIds.orEmpty())
        validateChannels(userId, req.scopeType, scopeKotlinId, channelIds)

        val row = alertRepository.createThreshold(
            scopeType = req.scopeType.name,
            scopeId = scopeKotlinId,
            metric = req.metric,
            thresholdValue = req.thresholdValue,
            thresholdState = req.thresholdState
        )
        thresholdChannelRepository.replaceForThreshold(row.id, channelIds)
        return row.toResponse(
            scopeName = scopeName(row.scopeType, row.scopeId, namesForNodes(listOf(row)), namesForServers(listOf(row))),
            canManage = true,
            channels = channelsByThreshold(listOf(row.id))[row.id].orEmpty()
        )
    }

    fun updateThreshold(userId: Uuid, id: Uuid, req: UpdateAlertThresholdRequest): AlertThresholdResponse {
        val row = alertRepository.findThresholdById(id) ?: throw NotFoundException("Threshold not found")
        val access = access(userId)
        if (!access.canRead(row.scopeType, row.scopeId)) throw ForbiddenException("Insufficient alert permissions for this threshold")
        if ((req.thresholdValue == null) == (req.thresholdState == null)) {
            throw UnprocessableException("Exactly one of threshold_value or threshold_state must be provided")
        }
        val scopeType = ScopeType.valueOf(row.scopeType)
        val channelIds = req.channelIds?.let { raw ->
            parseChannelIds(raw).also { validateChannels(userId, scopeType, row.scopeId, it) }
        }
        val triggerChanged = row.metric != req.metric ||
            row.thresholdValue != req.thresholdValue ||
            row.thresholdState != req.thresholdState
        val updated = alertRepository.updateThreshold(id, req.metric, req.thresholdValue, req.thresholdState)
            ?: throw NotFoundException("Threshold not found")
        if (triggerChanged) alertRepository.resolveEventsForThreshold(id, Clock.System.now())
        if (channelIds != null) thresholdChannelRepository.replaceForThreshold(id, channelIds)
        return updated.toResponse(
            scopeName = scopeName(updated.scopeType, updated.scopeId, namesForNodes(listOf(updated)), namesForServers(listOf(updated))),
            canManage = true,
            channels = channelsByThreshold(listOf(id))[id].orEmpty()
        )
    }

    fun updateThresholdChannels(userId: Uuid, id: Uuid, req: UpdateAlertThresholdChannelsRequest): AlertThresholdResponse {
        val row = alertRepository.findThresholdById(id) ?: throw NotFoundException("Threshold not found")
        val access = access(userId)
        if (!access.canRead(row.scopeType, row.scopeId)) throw ForbiddenException("Insufficient alert permissions for this threshold")
        val scopeType = ScopeType.valueOf(row.scopeType)
        val channelIds = parseChannelIds(req.channelIds.orEmpty())
        validateChannels(userId, scopeType, row.scopeId, channelIds)
        thresholdChannelRepository.replaceForThreshold(id, channelIds)
        return row.toResponse(
            scopeName = scopeName(row.scopeType, row.scopeId, namesForNodes(listOf(row)), namesForServers(listOf(row))),
            canManage = true,
            channels = channelsByThreshold(listOf(id))[id].orEmpty()
        )
    }

    fun deleteThreshold(userId: Uuid, id: Uuid) {
        val row = alertRepository.findThresholdById(id) ?: throw NotFoundException("Threshold not found")
        if (!access(userId).canRead(row.scopeType, row.scopeId)) {
            throw ForbiddenException("Insufficient alert permissions for this threshold")
        }
        alertRepository.deleteThreshold(id)
    }

    fun listEvents(userId: Uuid, scopeType: String?, scopeId: Uuid?, activeOnly: Boolean): List<AlertEventResponse> {
        val access = access(userId)
        val visibleThresholds = alertRepository.listThresholds(scopeType, scopeId)
            .filter { access.canRead(it.scopeType, it.scopeId) }
        if (visibleThresholds.isEmpty()) return emptyList()
        return alertRepository.listEvents(visibleThresholds.map { it.id }, activeOnly)
            .map { it.toResponse() }
    }

    fun listScopes(userId: Uuid): AlertScopeTargetsResponse {
        val targets = accessResolver.visibleTargets(userId, Permission.SERVER_ALERTS, Permission.NODE_ALERTS)
        if (!targets.allServers && targets.serverIds.isEmpty() && !targets.allNodes) {
            throw ForbiddenException("Insufficient alert permissions")
        }
        val nodes = if (targets.allNodes) {
            nodeRepository.listAll()
                .map { AlertScopeNode(it.id.toString(), it.displayName.ifBlank { it.hostname }) }
                .sortedBy { it.displayName.lowercase() }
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
        return AlertScopeTargetsResponse(
            nodes = nodes,
            servers = servers
                .map { AlertScopeServer(it.id.toString(), it.displayName.ifBlank { it.name }, it.networkId?.toString()) }
                .sortedBy { it.displayName.lowercase() }
        )
    }

    private fun parseChannelIds(raw: List<String>): List<Uuid> = raw.map {
        runCatching { Uuid.parse(it) }.getOrNull() ?: throw UnprocessableException("Invalid channel id")
    }.distinct()

    private fun validateChannels(userId: Uuid, scopeType: ScopeType, scopeId: Uuid, channelIds: List<Uuid>) {
        if (channelIds.isEmpty()) return
        val channels = channelRepository.findByIds(channelIds)
        if (channels.size != channelIds.size) throw UnprocessableException("One or more notification channels do not exist")
        val channelAccess = channelAccessResolver.resolve(userId)
        val target = when (scopeType) {
            ScopeType.SERVER -> ChannelTarget.Server(scopeId, serverRepository.findById(scopeId)?.networkId)
            ScopeType.NODE -> ChannelTarget.Node(scopeId)
            else -> null
        }
        for (channel in channels) {
            if (!channelAccess.canManage(channel.scopes)) {
                throw ForbiddenException("Insufficient notification permissions for channel '${channel.name}'")
            }
            if (!channel.enabled) throw UnprocessableException("Channel '${channel.name}' is disabled")
            if (target == null || !NotificationChannelScopeMatcher.covers(channel.scopes, target)) {
                throw UnprocessableException("Channel '${channel.name}' cannot be attached to this scope")
            }
        }
    }

    private fun channelsByThreshold(thresholdIds: List<Uuid>): Map<Uuid, List<AlertThresholdChannelResponse>> {
        if (thresholdIds.isEmpty()) return emptyMap()
        val links = thresholdChannelRepository.listChannelIdsByThresholds(thresholdIds)
        val channelIds = links.values.flatten().distinct()
        if (channelIds.isEmpty()) return emptyMap()
        val channels = channelRepository.findByIds(channelIds).associateBy { it.id }
        return links.mapValues { (_, ids) ->
            ids.mapNotNull { channels[it] }
                .map { AlertThresholdChannelResponse(it.id.toString(), it.name, it.type) }
        }
    }

    private fun access(userId: Uuid): AlertAccess {
        val access = accessResolver.alertAccess(userId)
        if (!access.any()) throw ForbiddenException("Insufficient alert permissions")
        return access
    }

    private fun namesForNodes(rows: List<AlertThresholdRow>): Map<Uuid, String> {
        val ids = rows.filter { it.scopeType == ScopeType.NODE.name }
            .map { it.scopeId }
            .distinct()
        if (ids.isEmpty()) return emptyMap()
        return nodeRepository.listByIds(ids)
            .associate { it.id to it.displayName.ifBlank { it.hostname } }
    }

    private fun namesForServers(rows: List<AlertThresholdRow>): Map<Uuid, String> {
        val ids = rows.filter { it.scopeType == ScopeType.SERVER.name }
            .map { it.scopeId }
            .distinct()
        if (ids.isEmpty()) return emptyMap()
        return serverRepository.listIds(ids)
            .associate { it.id to it.displayName.ifBlank { it.name } }
    }

    private fun scopeName(scopeType: String, scopeId: Uuid, nodeNames: Map<Uuid, String>, serverNames: Map<Uuid, String>): String? = when (scopeType) {
        ScopeType.NODE.name -> nodeNames[scopeId]
        ScopeType.SERVER.name -> serverNames[scopeId]
        else -> null
    }
}

private fun AlertThresholdRow.toResponse(scopeName: String?, canManage: Boolean, channels: List<AlertThresholdChannelResponse>) = AlertThresholdResponse(
    id = id.toString(),
    scopeType = ScopeType.valueOf(scopeType),
    scopeId = scopeId.toString(),
    scopeName = scopeName,
    canManage = canManage,
    metric = metric,
    thresholdValue = thresholdValue,
    thresholdState = thresholdState,
    createdAt = createdAt,
    channels = channels
)

private fun AlertEventRow.toResponse() = AlertEventResponse(
    id = id.toString(),
    thresholdId = thresholdId.toString(),
    message = message,
    firedAt = firedAt,
    resolvedAt = resolvedAt
)
