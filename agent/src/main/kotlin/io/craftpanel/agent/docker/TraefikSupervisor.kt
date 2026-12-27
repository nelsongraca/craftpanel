package io.craftpanel.agent.docker

import io.craftpanel.agent.runtime.OutboundSink
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min
import kotlin.time.Duration.Companion.seconds

/** Process-scoped supervisor for the managed per-host Traefik container. */
class TraefikSupervisor(private val provisioner: TraefikProvisioner, private val networkManager: NetworkManager, private val enabled: Boolean = true, private val out: OutboundSink? = null) {

    private val log = LoggerFactory.getLogger(TraefikSupervisor::class.java)
    private val _isRunning = AtomicBoolean(false)
    private val _updateAvailable = AtomicBoolean(false)

    @Volatile
    private var lastRunning = false

    @Volatile
    private var lastUpdateAvailable = false

    @Volatile
    private var lastHttpPort = -1

    private val provisionMutex = Mutex()
    private var reconciledAttachments = false

    val isRunning: Boolean get() = _isRunning.get()
    val updateAvailable: Boolean get() = enabled && _updateAvailable.get()
    val httpPort: Int get() = provisioner.httpPort

    suspend fun run() {
        if (!enabled) {
            log.info("traefik management disabled (TRAEFIK_ENABLED=false)")
            _isRunning.set(true)
            publishStatus()
            return
        }
        var backoffSeconds = 5L
        while (true) {
            val ok = provisionMutex.withLock { provision() }
            if (ok) {
                delay(HEALTHY_INTERVAL)
                backoffSeconds = 5L
            } else {
                delay(backoffSeconds.seconds)
                backoffSeconds = min(backoffSeconds * 2, 120L)
            }
        }
    }

    /** Runs [TraefikProvisioner.ensureRunning] now; server starts with a Bedrock route depend on it. */
    suspend fun ensureReady() {
        if (!enabled) return
        provisionMutex.withLock { provision() }
    }

    private fun provision(): Boolean = runCatching {
        val provisioned = provisioner.ensureRunning()
        if (provisioned || !reconciledAttachments) {
            networkManager.reconcileTraefikAttachments()
            reconciledAttachments = true
        }
        _isRunning.set(true)
        _updateAvailable.set(provisioner.updateAvailable)
        publishStatus()
        log.debug("traefik running (updateAvailable={}, httpPort={})", updateAvailable, httpPort)
    }.onFailure { e ->
        _isRunning.set(false)
        publishStatus()
        log.warn("traefik provisioning failed: ${e.message}")
    }.isSuccess

    /** Explicit operator recreate action, serialized with the periodic loop. */
    suspend fun recreateNow() {
        if (!enabled) return
        provisionMutex.withLock {
            runCatching {
                provisioner.recreateNow()
                networkManager.reconcileTraefikAttachments()
                reconciledAttachments = true
                _isRunning.set(true)
                _updateAvailable.set(provisioner.updateAvailable)
            }.onFailure { e ->
                _isRunning.set(false)
                log.warn("Explicit traefik recreate failed: ${e.message}")
            }
            publishStatus()
        }
    }

    private fun publishStatus() {
        val running = _isRunning.get()
        val update = _updateAvailable.get()
        val port = httpPort
        if (running == lastRunning && update == lastUpdateAvailable && port == lastHttpPort) return
        lastRunning = running
        lastUpdateAvailable = update
        lastHttpPort = port
        out?.tryTraefikStatus(running, update, port)
    }

    companion object {
        private val HEALTHY_INTERVAL = 60.seconds
    }
}
