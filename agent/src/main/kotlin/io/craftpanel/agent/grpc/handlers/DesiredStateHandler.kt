package io.craftpanel.agent.grpc.handlers

import io.craftpanel.agent.desired.ConvergenceLoop
import io.craftpanel.proto.ServerDesiredState

/**
 * Routes container-lifecycle intent into the [ConvergenceLoop].
 *
 * All lifecycle actions (start/stop/restart, spec edits) arrive as `ServerDesiredState` envelopes;
 * the legacy one-shot payloads were removed in the desired-state cut-over.
 *
 * [removeServer] is serialized with convergence and tears down under the per-server lock —
 * permanent deletion is not an idempotent convergence (no desired-state; the server is gone).
 */
class DesiredStateHandler(private val loop: ConvergenceLoop) {

    fun handleDesiredState(env: ServerDesiredState) {
        // Keep the data-dir override registry in step with the spec before convergence so path
        // resolution (canonical root, symlink) matches the bind mount the operator will use.
        if (env.hasSpec()) ServerDataDirs.put(env.serverId, env.spec.dataDirName)
        loop.applyDesired(env)
    }

    suspend fun removeServer(serverId: String, teardown: suspend () -> Unit) {
        try {
            loop.removeServer(serverId, teardown)
        } finally {
            // Keep the override until teardown (data-dir deletion resolves paths through it), then
            // clear it even if teardown throws. Blank ids are rsync-receiver cleanup, not servers.
            if (serverId.isNotEmpty()) ServerDataDirs.remove(serverId)
        }
    }
}
