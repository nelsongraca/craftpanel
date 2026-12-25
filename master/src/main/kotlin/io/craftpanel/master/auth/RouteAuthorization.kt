package io.craftpanel.master.auth

import io.craftpanel.master.service.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.auth.jwt.*
import io.ktor.server.request.*
import io.ktor.util.AttributeKey
import kotlin.uuid.Uuid

private val AccessResolverKey = AttributeKey<AccessResolver>("craftpanel.accessResolver")
private val SessionGuardKey = AttributeKey<SessionGuard>("craftpanel.sessionGuard")
private val ValidatedSessionKey = AttributeKey<SessionUser>("craftpanel.validatedSession")

/** Installs the process's [AccessResolver] and [SessionGuard] for the route-authorization helpers. */
fun Application.installAccessResolver(resolver: AccessResolver, sessionGuard: SessionGuard) {
    attributes.put(AccessResolverKey, resolver)
    attributes.put(SessionGuardKey, sessionGuard)
}

/** The installed [AccessResolver] for this application call. */
fun ApplicationCall.accessResolver(): AccessResolver = application.attributes.getOrNull(AccessResolverKey) ?: error("AccessResolver not installed")

/** The installed [SessionGuard] for this application. */
private fun ApplicationCall.sessionGuard(): SessionGuard = application.attributes.getOrNull(SessionGuardKey) ?: error("SessionGuard not installed")

/** Result of a successful server-scoped authorization check. */
data class AuthorizedServer(val serverId: Uuid, val networkId: Uuid?, val userId: Uuid)

private val PASSWORD_CHANGE_ALLOWED_PATHS = setOf(
    "/api/auth/change-password",
    "/api/auth/me",
    "/api/auth/logout",
    "/api/auth/logout-all"
)

private fun ApplicationCall.validatedSession(): SessionUser {
    attributes.getOrNull(ValidatedSessionKey)?.let { return it }
    val payload = principal<JWTPrincipal>()?.payload ?: throw UnauthorizedException("Invalid session")
    val userId = payload.subject?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        ?: throw UnauthorizedException("Invalid session")
    val sidClaim = payload.getClaim("sid").takeIf { !it.isMissing && !it.isNull }?.asString()
    val sessionFamilyId = sidClaim?.let {
        runCatching { Uuid.parse(it) }.getOrNull() ?: throw UnauthorizedException("Invalid session")
    }
    val session = sessionGuard().requireSession(userId, sessionFamilyId)
    attributes.put(ValidatedSessionKey, session)
    return session
}

/**
 * The authenticated user id parsed from the JWT principal, validated against the current user and
 * session state. Enforces the forced-password-change block for every route except the pending
 * password-change endpoints. The one JWT-user helper for normal routes in master.
 */
fun ApplicationCall.authUserId(): Uuid {
    val session = validatedSession()
    if (session.mustChangePassword && request.path() !in PASSWORD_CHANGE_ALLOWED_PATHS) {
        throw ForbiddenException("Password change required")
    }
    return session.userId
}

/**
 * Same validation as [authUserId], but skips the forced-password-change block. Only for routes a
 * user with `must_change_password` must still be able to reach (change-password, me, logout-all).
 */
fun ApplicationCall.authUserIdAllowPasswordChange(): Uuid = validatedSession().userId

/**
 * Server-scoped authorization seam: parse `{id}`, resolve its network scope, and
 * check [permission]. Throws on any failure (mapped to 400/404/403 by StatusPages);
 * returns the resolved scope on success.
 *
 * Replaces the copy-pasted prelude (parse → scope → hasPermission) in every
 * server-scoped handler.
 */
fun ApplicationCall.requireServerPermission(permission: Permission): AuthorizedServer {
    val userId = authUserId()
    val serverId = parameters["id"]?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        ?: throw BadRequestException("Invalid server ID")
    return requireServerPermission(serverId, permission, userId)
}

/**
 * Server-scoped guard for handlers whose server id does not come from the `{id}` path parameter
 * (e.g. derived from a `migrationId`). Same failure modes as [requireServerPermission].
 */
fun ApplicationCall.requireServerPermission(serverId: Uuid, permission: Permission): AuthorizedServer = requireServerPermission(serverId, permission, authUserId())

private fun ApplicationCall.requireServerPermission(serverId: Uuid, permission: Permission, userId: Uuid): AuthorizedServer {
    val scope = ServerLookup.scope(serverId)
        ?: throw NotFoundException("Server not found")
    if (!accessResolver().hasPermission(userId, permission, serverId = serverId, networkId = scope.networkId)) {
        throw ForbiddenException("Insufficient permissions")
    }
    return AuthorizedServer(serverId, scope.networkId, userId)
}

/**
 * Network-scoped guard: parse `{id}`, confirm the network exists, and check [permission].
 * Throws [BadRequestException]/[NotFoundException]/[ForbiddenException] on failure; returns the
 * resolved network id on success.
 */
fun ApplicationCall.requireNetworkPermission(permission: Permission): Uuid {
    val networkId = parameters["id"]?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        ?: throw BadRequestException("Invalid network ID")
    if (!NetworkLookup.exists(networkId)) throw NotFoundException("Network not found")
    requireNetworkPermission(networkId, permission)
    return networkId
}

/**
 * Network-scoped guard when the network id comes from elsewhere (e.g. a request body) rather than
 * the `{id}` path parameter. The caller/service owns the "network exists" check.
 */
fun ApplicationCall.requireNetworkPermission(networkId: Uuid, permission: Permission) {
    val userId = authUserId()
    if (!accessResolver().hasPermission(userId, permission, networkId = networkId)) {
        throw ForbiddenException("Insufficient permissions")
    }
}

/**
 * Global/network-scoped authorization seam: check [permission] with no resource id.
 * Throws [ForbiddenException] (mapped to 403) on failure.
 */
fun ApplicationCall.requirePermission(permission: Permission) {
    val userId = authUserId()
    if (!accessResolver().hasPermission(userId, permission)) {
        throw ForbiddenException("Insufficient permissions")
    }
}
