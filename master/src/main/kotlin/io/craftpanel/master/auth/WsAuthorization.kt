package io.craftpanel.master.auth

import io.ktor.server.application.*
import io.ktor.websocket.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/**
 * The one seam that authorizes a WebSocket connection. Sockets cannot answer with an HTTP status,
 * so a failed check is returned as [Access.Denied] carrying the close code + message, and the route
 * closes the session. Replaces the ticket-consume → scope-lookup → permission-check prelude that
 * was copy-pasted across the console, migration, and dashboard sockets.
 */
class WsAuthorization(private val wsTicketService: WsTicketService, private val accessResolver: AccessResolver) {

    sealed interface Access {

        data class Granted(val userId: Uuid, val serverId: Uuid, val networkId: Uuid?) : Access

        data class Denied(val message: String, val codes: CloseReason.Codes = CloseReason.Codes.VIOLATED_POLICY) : Access
    }

    /** Consume the `?ticket=` WS ticket, or null when absent or invalid/expired. */
    fun consumeTicket(call: ApplicationCall): Uuid? = call.request.queryParameters["ticket"]?.let { wsTicketService.consume(it) }

    /**
     * Authorize a server-scoped socket: consume the ticket, resolve the server (from [serverId] or
     * the `{id}` path parameter), and check [permission]. The ticket is always consumed first so an
     * unauthenticated client can never distinguish "resource exists" from "resource missing".
     */
    fun authorizeServerSocket(call: ApplicationCall, permission: Permission, serverId: Uuid? = null): Access {
        val userId = consumeTicket(call)
            ?: return Access.Denied("Invalid or expired ticket")
        val id = serverId ?: call.parameters["id"]?.let { runCatching { Uuid.parse(it) }.getOrNull() }
            ?: return Access.Denied("Missing server ID", CloseReason.Codes.NORMAL)
        return authorizeServer(userId, permission, id)
    }

    /**
     * Permission check for a socket whose user is already authenticated (its ticket has been
     * consumed). Used when the server id comes from a lookup performed after ticket consumption.
     */
    fun authorizeServer(userId: Uuid, permission: Permission, serverId: Uuid): Access {
        val scope = ServerLookup.scope(serverId)
            ?: return Access.Denied("Server not found", CloseReason.Codes.NORMAL)
        if (!accessResolver.hasPermission(userId, permission, serverId, scope.networkId)) {
            return Access.Denied("Insufficient permissions")
        }
        return Access.Granted(userId, serverId, scope.networkId)
    }

    /** Re-check a socket's permission (used by the periodic revalidation loop). */
    fun hasPermission(userId: Uuid, permission: Permission, serverId: Uuid? = null, networkId: Uuid? = null): Boolean = accessResolver.hasPermission(userId, permission, serverId, networkId)
}

private val wsAuthorizationLog = LoggerFactory.getLogger("io.craftpanel.master.auth.WsAuthorization")

/**
 * Runs [check] every [interval] on the socket's scope; when it returns false, runs [onRevoked] and
 * stops. A failure (exception) fails closed: it is logged and treated as revoked rather than
 * keeping a socket alive whose permissions can no longer be verified.
 */
fun CoroutineScope.revalidatePeriodically(interval: Duration = 5.minutes, check: () -> Boolean, onRevoked: suspend () -> Unit): Job = launch {
    while (true) {
        delay(interval)
        val allowed = try {
            check()
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            wsAuthorizationLog.warn("WebSocket authorization revalidation failed; closing session", ex)
            false
        }
        if (!allowed) {
            onRevoked()
            break
        }
    }
}
