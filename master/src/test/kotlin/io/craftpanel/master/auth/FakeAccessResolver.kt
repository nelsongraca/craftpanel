package io.craftpanel.master.auth

import kotlin.uuid.Uuid

/**
 * Test adapter for [AccessResolver]: tests declare grants at scopes and known servers/networks
 * instead of seeding H2. Derivation mirrors the default adapter's `GrantIndex` behaviour.
 */
class FakeAccessResolver : AccessResolver {

    private data class UserGrants(val assignments: MutableList<AssignmentScope> = mutableListOf(), val permissionsByGroup: MutableMap<Uuid, Set<String>> = mutableMapOf())

    private val grantsByUser = mutableMapOf<Uuid, UserGrants>()
    private val serverNetworkIds = mutableMapOf<Uuid, Uuid?>()
    private val networkIds = mutableSetOf<Uuid>()

    /** Record a known server and its network so server expansion/permission maps can see it. */
    fun addServer(serverId: Uuid, networkId: Uuid? = null): Uuid {
        serverNetworkIds[serverId] = networkId
        networkId?.let { networkIds.add(it) }
        return serverId
    }

    fun addNetwork(networkId: Uuid = Uuid.random()): Uuid {
        networkIds.add(networkId)
        return networkId
    }

    fun grant(userId: Uuid, permission: Permission, scopeType: ScopeType = ScopeType.GLOBAL, scopeId: Uuid? = null, node: String = permission.node) {
        val grants = grantsByUser.getOrPut(userId) { UserGrants() }
        val groupId = Uuid.random()
        grants.assignments.add(AssignmentScope(groupId, scopeType.name, scopeId))
        grants.permissionsByGroup[groupId] = setOf(node)
    }

    private fun indexFor(userId: Uuid): GrantIndex? {
        val grants = grantsByUser[userId] ?: return null
        return GrantIndex.from(grants.assignments, grants.permissionsByGroup)
    }

    override fun permissionsFor(userId: Uuid, serverId: Uuid?, networkId: Uuid?): Set<String> = indexFor(userId)?.permissionsFor(serverId, networkId) ?: emptySet()

    override fun hasPermission(userId: Uuid, permission: Permission, serverId: Uuid?, networkId: Uuid?): Boolean = permissionsFor(userId, serverId, networkId).any { permission.isGrantedBy(it) }

    override fun scopesGranting(userId: Uuid, permission: Permission): ScopeSet = indexFor(userId)?.scopesGranting(permission) ?: ScopeSet(false, emptySet(), emptySet())

    override fun serverPermissions(userId: Uuid, required: Permission): Map<Uuid, Set<String>> {
        val index = indexFor(userId) ?: return emptyMap()
        return buildMap {
            for ((serverId, networkId) in serverNetworkIds) {
                val granted = index.permissionsFor(serverId, networkId)
                if (granted.any { required.isGrantedBy(it) }) put(serverId, granted)
            }
        }
    }

    override fun networkPermissions(userId: Uuid, required: Permission): Map<Uuid, Set<String>> {
        val index = indexFor(userId) ?: return emptyMap()
        return buildMap {
            for (networkId in networkIds) {
                val granted = index.permissionsFor(networkId = networkId)
                if (granted.any { required.isGrantedBy(it) }) put(networkId, granted)
            }
        }
    }

    override fun visibleTargets(userId: Uuid, serverPermission: Permission, nodePermission: Permission): VisibleTargets {
        val index = indexFor(userId) ?: return VisibleTargets(false, emptySet(), emptySet(), false)
        val serverScopes = index.scopesGranting(serverPermission)
        val allNodes = index.scopesGranting(nodePermission).global
        if (serverScopes.global) return VisibleTargets(true, emptySet(), emptySet(), allNodes)
        if (serverScopes.isEmpty) return VisibleTargets(false, emptySet(), emptySet(), allNodes)
        val serverIds = serverNetworkIds.filter { (serverId, networkId) ->
            serverId in serverScopes.serverIds || (networkId != null && networkId in serverScopes.networkIds)
        }.keys
        return VisibleTargets(false, serverIds, serverScopes.networkIds, allNodes)
    }

    override fun invalidate(userId: Uuid) = Unit

    override fun invalidateAll() = Unit
}
