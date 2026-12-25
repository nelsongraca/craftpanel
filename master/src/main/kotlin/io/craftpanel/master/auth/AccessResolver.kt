package io.craftpanel.master.auth

import kotlin.uuid.Uuid

/**
 * Targets a user can see for a paired server/node permission, with network-scoped server grants
 * already expanded into concrete [serverIds] so callers can check one server id without carrying
 * its network id.
 */
data class VisibleTargets(val allServers: Boolean, val serverIds: Set<Uuid>, val networkIds: Set<Uuid>, val allNodes: Boolean)

/**
 * The one permission-resolution seam for routes, services, WebSockets, and alert delivery.
 * Answers permission and scope questions over a cached [GrantIndex] without exposing the cache or
 * database loading to callers. Tests inject a fake implementation with grants instead of seeding
 * H2.
 */
interface AccessResolver {

    fun permissionsFor(userId: Uuid, serverId: Uuid? = null, networkId: Uuid? = null): Set<String>

    fun hasPermission(userId: Uuid, permission: Permission, serverId: Uuid? = null, networkId: Uuid? = null): Boolean

    fun scopesGranting(userId: Uuid, permission: Permission): ScopeSet

    /**
     * Resolves, for every server the user has [required] on, the union of permissions granted by
     * their GLOBAL, SERVER-scoped, and NETWORK-scoped group assignments. Keyed by server id.
     */
    fun serverPermissions(userId: Uuid, required: Permission = Permission.SERVER_VIEW): Map<Uuid, Set<String>>

    /**
     * Resolves, for every network the user can see, the union of permissions granted by their
     * GLOBAL and NETWORK-scoped group assignments. Keyed by network id.
     */
    fun networkPermissions(userId: Uuid, required: Permission = Permission.NETWORK_VIEW): Map<Uuid, Set<String>>

    /**
     * Resolves the visible targets for [serverPermission] and [nodePermission]. Global server
     * access sets [VisibleTargets.allServers] and skips server queries; scoped access expands
     * granted network ids into [VisibleTargets.serverIds] via one visibility query.
     */
    fun visibleTargets(userId: Uuid, serverPermission: Permission, nodePermission: Permission): VisibleTargets

    /** Drop a user's cached grants (call after changing their assignments or group permissions). */
    fun invalidate(userId: Uuid)

    /** Drop every cached grant set (call after a group's permissions change). */
    fun invalidateAll()
}
