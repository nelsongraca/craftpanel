package io.craftpanel.agent.grpc

import com.google.protobuf.timestamp
import io.craftpanel.agent.config.AgentConfig
import io.craftpanel.agent.config.RuntimeSettingsStore
import io.craftpanel.agent.desired.DesiredStateStore
import io.craftpanel.agent.grpc.handlers.serverDataRoot
import io.craftpanel.agent.runtime.OutboundSink
import io.craftpanel.proto.ServerDesiredState
import io.craftpanel.proto.ServerDiskUsageUpdate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Slow-cadence owner of per-server data directory size.
 *
 * Sizing a directory means walking its metadata once, which is real I/O on the node, so this runs
 * far slower than [MetricsPump] and is deliberately serialised: every [TICK] it measures at most
 * **one** server — the one whose last sample is oldest — so a node with many servers spreads the
 * work instead of bursting.
 *
 * The per-server cadence is install-wide and pushed live by master
 * ([io.craftpanel.agent.config.RuntimeSettings.diskUsageRunningIntervalSeconds] /
 * `…StoppedIntervalSeconds`), because a running world grows constantly while a stopped server's
 * data only moves through uploads, edits and backups. `0` disables sampling for that state. Values
 * are read on every tick, so a settings change applies without a reconnect or restart.
 *
 * Gated on connectivity like the metrics pump: a sample taken while the control stream is down could
 * only be dropped, and the walk cost is not worth paying for that. The value master has is therefore
 * always a little stale — `recorded_at` travels with it so the UI can say how stale.
 */
class DiskUsageSampler(
    private val store: DesiredStateStore,
    private val config: AgentConfig,
    private val settingsStore: RuntimeSettingsStore,
    private val out: OutboundSink,
    private val clock: () -> Long = System::currentTimeMillis
) {

    private val log = LoggerFactory.getLogger(DiskUsageSampler::class.java)

    /** Wall-clock millis of the last sample attempt per server. Kept in memory: a restart re-measures. */
    private val lastSampleMillis = ConcurrentHashMap<String, Long>()

    suspend fun run() {
        while (true) {
            out.connected.first { it }
            val settings = settingsStore.current()
            log.info(
                "Disk usage sampling resumed (running={}s, stopped={}s)",
                settings.diskUsageRunningIntervalSeconds,
                settings.diskUsageStoppedIntervalSeconds
            )
            while (out.connected.value) {
                runCatching { tick() }
                    .onFailure { e ->
                        if (e is CancellationException) throw e
                        log.warn("Disk usage sample failed — keeping the loop alive", e)
                    }
                delay(TICK)
            }
            log.info("Disk usage sampling paused — agent disconnected")
        }
    }

    /**
     * Measures the stalest due server, if any. Internal so tests can drive a single sample instead of
     * waiting out [TICK]. Returns the server whose size was sampled and emitted.
     */
    internal suspend fun tick(): String? {
        val now = clock()
        val settings = settingsStore.current()
        val candidates = store.all()
            .filter { it.desired != ServerDesiredState.Desired.DESIRED_UNSPECIFIED }
        // Drop bookkeeping for servers master no longer assigns to this node.
        val known = candidates.mapTo(HashSet()) { it.serverId }
        lastSampleMillis.keys.toList()
            .filter { it !in known }
            .forEach { lastSampleMillis.remove(it) }

        val next = candidates
            .filter { state ->
                val interval = intervalFor(
                    state.desired,
                    settings.diskUsageRunningIntervalSeconds,
                    settings.diskUsageStoppedIntervalSeconds
                )
                isDue(state.serverId, interval, now)
            }
            .minByOrNull { lastSampleMillis[it.serverId] ?: 0L }
            ?: return null

        // Recorded before the walk: a walk that outlives the tick interval must not be re-picked and
        // must not run concurrently with itself.
        lastSampleMillis[next.serverId] = now

        // dataBasePath, NOT hostDataBasePath: this walk happens inside the agent container, where the
        // data is mounted at DATA_PATH (/data). hostDataBasePath is only for paths handed to Docker
        // or rsync (bind-mount sources), and does not exist in this filesystem namespace.
        val dir = runCatching { serverDataRoot(config.dataBasePath, next.serverId) }
            .getOrElse { e ->
                log.debug("No data directory for server {}: {}", next.serverId, e.message)
                return null
            }
        val walkStarted = TimeSource.Monotonic.markNow()
        val bytes = withContext(Dispatchers.IO) {
            val job = coroutineContext[Job]
            DirectoryUsage.apparentBytes(dir) { job?.isActive == false }
        } ?: return null
        val walkMillis = walkStarted.elapsedNow().inWholeMilliseconds

        out.sendTelemetry {
            diskUsage = ServerDiskUsageUpdate.newBuilder()
                .setServerId(next.serverId)
                .setUsedBytes(bytes)
                .setRecordedAt(
                    timestamp {
                        val now = Instant.now()
                        seconds = now.epochSecond
                        nanos = now.nano
                    }
                )
                .build()
        }
        log.debug("Sampled disk usage for server {}: {} bytes in {} ms", next.serverId, bytes, walkMillis)
        return next.serverId
    }

    /** [interval] of zero disables sampling for that desired state. */
    private fun isDue(serverId: String, interval: Duration, now: Long): Boolean {
        if (interval <= Duration.ZERO) return false
        val last = lastSampleMillis[serverId] ?: return true
        return now - last >= interval.inWholeMilliseconds
    }

    private fun intervalFor(desired: ServerDesiredState.Desired, runningSeconds: Int, stoppedSeconds: Int): Duration {
        val seconds = when (desired) {
            ServerDesiredState.Desired.RUNNING -> runningSeconds
            else -> stoppedSeconds
        }
        return seconds.coerceAtLeast(0).seconds
    }

    companion object {

        /** One opportunity per minute; each opportunity samples at most one server. */
        val TICK: Duration = 1.minutes
    }
}
