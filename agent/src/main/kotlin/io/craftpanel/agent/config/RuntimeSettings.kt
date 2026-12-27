package io.craftpanel.agent.config

import io.craftpanel.proto.AgentRuntimeSettings
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Install-wide agent runtime tuning pushed by master. Defaults mirror master's `Settings` defaults
 * exactly, so a fresh agent — or one talking to a master that predates the snapshot — behaves
 * precisely as before.
 */
@Serializable
data class RestartBudgetSettings(
    /** Consecutive failed starts/crashes allowed before the server is reported crash-looped. */
    val maxAttempts: Int = 5,
    /** How long a run must last to clear the crash history (a run this long is not a loop). */
    val windowSeconds: Long = 600
)

@Serializable
data class RuntimeSettings(
    val metricsPollIntervalSeconds: Int = 5,
    val metricsCollectionConcurrency: Int = 8,
    // 0 disables the convergence backstop sweep.
    val reconcileIntervalSeconds: Int = 30,
    val restartBudget: RestartBudgetSettings = RestartBudgetSettings(),
    val jvmMetricsPollIntervalSeconds: Int = 30,
    // Best-effort pre-pull cadence for every managed server image and the mc-router image, so an
    // update is already local when it is applied at the next restart. 0 disables pre-pulling.
    val imageRefreshIntervalSeconds: Int = 86_400,
    // mc-router image from master's DB. Blank means "no preference" — fall back to MCROUTER_IMAGE.
    val mcRouterImage: String = "",
    // traefik image from master's DB. Blank falls back to TRAEFIK_IMAGE.
    val traefikImage: String = "",
    // Per-server data directory sizing cadence, split by desired state. 0 disables sampling for
    // that state. The agent still samples at most one server per minute, so these are per-server
    // intervals rather than a sweep period.
    val diskUsageRunningIntervalSeconds: Int = 3600,
    val diskUsageStoppedIntervalSeconds: Int = 21_600
) {

    companion object {

        val DEFAULTS = RuntimeSettings()

        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Converts a pushed snapshot. Returns null for an all-zero message — the wire signal for
         * "this master predates runtime settings", which must leave the cached/default values alone.
         * `reconcileIntervalSeconds = 0` is a legitimate value from a current master, so the guard is
         * on the *whole* snapshot being zero, not on that field.
         */
        fun fromProto(proto: AgentRuntimeSettings): RuntimeSettings? {
            val allZero = proto.metricsPollIntervalSeconds == 0 &&
                proto.metricsCollectionConcurrency == 0 &&
                proto.reconcileIntervalSeconds == 0 &&
                proto.jvmMetricsPollIntervalSeconds == 0 &&
                proto.imageRefreshIntervalSeconds == 0 &&
                proto.mcRouterImage.isBlank() &&
                proto.traefikImage.isBlank() &&
                proto.diskUsageRunningIntervalSeconds == 0 &&
                proto.diskUsageStoppedIntervalSeconds == 0 &&
                proto.restartBudget.maxAttempts == 0 &&
                proto.restartBudget.windowSeconds == 0L
            if (allZero) return null
            return RuntimeSettings(
                metricsPollIntervalSeconds = proto.metricsPollIntervalSeconds.coerceAtLeast(1),
                metricsCollectionConcurrency = proto.metricsCollectionConcurrency.coerceAtLeast(1),
                reconcileIntervalSeconds = proto.reconcileIntervalSeconds.coerceAtLeast(0),
                restartBudget = RestartBudgetSettings(
                    maxAttempts = proto.restartBudget.maxAttempts.coerceAtLeast(0),
                    windowSeconds = proto.restartBudget.windowSeconds.coerceAtLeast(1)
                ),
                jvmMetricsPollIntervalSeconds = proto.jvmMetricsPollIntervalSeconds.coerceAtLeast(1),
                imageRefreshIntervalSeconds = proto.imageRefreshIntervalSeconds.coerceAtLeast(0),
                mcRouterImage = proto.mcRouterImage,
                traefikImage = proto.traefikImage,
                diskUsageRunningIntervalSeconds = proto.diskUsageRunningIntervalSeconds.coerceAtLeast(0),
                diskUsageStoppedIntervalSeconds = proto.diskUsageStoppedIntervalSeconds.coerceAtLeast(0)
            )
        }

        fun decode(raw: String): RuntimeSettings? = runCatching { json.decodeFromString<RuntimeSettings>(raw) }.getOrNull()

        fun encode(settings: RuntimeSettings): String = json.encodeToString(settings)
    }
}
