package io.craftpanel.master.auth

import io.craftpanel.master.service.repo.GroupRepository
import io.craftpanel.master.service.repo.NetworkRepository
import io.craftpanel.master.service.repo.ServerRepository
import io.craftpanel.master.service.repo.UserRepository
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/**
 * Default [AccessResolver] over a cached [GrantIndex]. Resolved grants are cached briefly because
 * WS fan-out evaluates visibility once per agent event per client. Assignments and group
 * permissions change rarely, and live sockets are revalidated every 5 minutes, so a 60s window is
 * well within existing staleness.
 */
class GrantIndexAccessResolver(
    private val userRepository: UserRepository,
    private val groupRepository: GroupRepository,
    private val serverRepository: ServerRepository,
    private val networkRepository: NetworkRepository,
    private val cacheTtlNanos: Long = DEFAULT_CACHE_TTL_NANOS,
    private val nowNanos: () -> Long = System::nanoTime
) : AccessResolver {

    private data class CachedIndex(val index: GrantIndex?, val expiresAtNanos: Long)

    private val indexCache = ConcurrentHashMap<Uuid, CachedIndex>()

    override fun permissionsFor(userId: Uuid, serverId: Uuid?, networkId: Uuid?): Set<String> = cachedIndex(userId)?.permissionsFor(serverId, networkId) ?: emptySet()

    override fun hasPermission(userId: Uuid, permission: Permission, serverId: Uuid?, networkId: Uuid?): Boolean = permissionsFor(userId, serverId, networkId).any { permission.isGrantedBy(it) }

    override fun scopesGranting(userId: Uuid, permission: Permission): ScopeSet = cachedIndex(userId)?.scopesGranting(permission) ?: ScopeSet(false, emptySet(), emptySet())

    override fun serverPermissions(userId: Uuid, required: Permission): Map<Uuid, Set<String>> {
        val index = cachedIndex(userId) ?: return emptyMap()
        val scopes = index.scopesGranting(required)
        if (scopes.isEmpty) return emptyMap()
        val servers = if (scopes.global) {
            serverRepository.listAll()
        } else {
            serverRepository.listByVisibility(scopes.networkIds.toList(), scopes.serverIds.toList())
        }
        return buildMap {
            for (server in servers) {
                val granted = index.permissionsFor(server.id, server.networkId)
                if (granted.any { required.isGrantedBy(it) }) put(server.id, granted)
            }
        }
    }

    override fun networkPermissions(userId: Uuid, required: Permission): Map<Uuid, Set<String>> {
        val index = cachedIndex(userId) ?: return emptyMap()
        val scopes = index.scopesGranting(required)
        if (scopes.isEmpty) return emptyMap()
        val networks = if (scopes.global) {
            networkRepository.listAll()
        } else {
            networkRepository.listByIds(scopes.networkIds.toList())
        }
        return buildMap {
            for (network in networks) {
                val granted = index.permissionsFor(networkId = network.id)
                if (granted.any { required.isGrantedBy(it) }) put(network.id, granted)
            }
        }
    }

    override fun visibleTargets(userId: Uuid, serverPermission: Permission, nodePermission: Permission): VisibleTargets {
        val index = cachedIndex(userId) ?: return VisibleTargets(false, emptySet(), emptySet(), false)
        val serverScopes = index.scopesGranting(serverPermission)
        val allNodes = index.scopesGranting(nodePermission).global
        if (serverScopes.global) return VisibleTargets(allServers = true, serverIds = emptySet(), networkIds = emptySet(), allNodes = allNodes)
        if (serverScopes.isEmpty) return VisibleTargets(allServers = false, serverIds = emptySet(), networkIds = emptySet(), allNodes = allNodes)

        val servers = serverRepository.listByVisibility(serverScopes.networkIds.toList(), serverScopes.serverIds.toList())
        return VisibleTargets(
            allServers = false,
            serverIds = servers.mapTo(mutableSetOf()) { it.id },
            networkIds = serverScopes.networkIds,
            allNodes = allNodes
        )
    }

    override fun invalidate(userId: Uuid) {
        indexCache.remove(userId)
    }

    override fun invalidateAll() {
        indexCache.clear()
    }

    private fun cachedIndex(userId: Uuid): GrantIndex? {
        val now = nowNanos()
        indexCache[userId]?.let { cached ->
            if (now < cached.expiresAtNanos) return cached.index
        }
        val loaded = loadGrantIndex(userRepository, groupRepository, userId)
        indexCache[userId] = CachedIndex(loaded, now + cacheTtlNanos)
        return loaded
    }

    companion object {
        const val DEFAULT_CACHE_TTL_NANOS = 60_000_000_000L
    }
}
