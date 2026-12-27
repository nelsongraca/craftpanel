package io.craftpanel.agent.docker

import com.github.dockerjava.api.DockerClient
import com.github.dockerjava.api.command.InspectContainerResponse
import com.github.dockerjava.api.exception.ConflictException
import com.github.dockerjava.api.exception.NotModifiedException
import com.github.dockerjava.api.model.AccessMode
import com.github.dockerjava.api.model.Bind
import com.github.dockerjava.api.model.ExposedPort
import com.github.dockerjava.api.model.HostConfig
import com.github.dockerjava.api.model.Ports
import com.github.dockerjava.api.model.RestartPolicy
import com.github.dockerjava.api.model.Volume
import io.craftpanel.common.DockerLabels
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Provisions the per-host managed Traefik container used for NetherNet HTTP signalling.
 *
 * Mirrors [McRouterProvisioner]: one shared container per host, Docker-provider label discovery,
 * explicit image update flow (never recreate a healthy container on same-tag pull), and drift
 * detection that recreates only when the configured container shape changed.
 */
class TraefikProvisioner(
    private val docker: DockerClient,
    private val imageProvider: () -> String,
    private val updateOnStart: Boolean,
    private val networkName: String = "",
    containerNameOverride: String = "",
    private val logLevel: String = DEFAULT_LOG_LEVEL,
    val httpPort: Int = DEFAULT_HTTP_PORT,
    private val socketGidProvider: () -> String? = ::readDockerSocketGid
) {

    companion object {
        const val DEFAULT_LOG_LEVEL = "warn"
        const val DEFAULT_HTTP_PORT = 19132

        fun traefikArgs(httpPort: Int, logLevel: String): List<String> = listOf(
            "--entrypoints.bedrock.address=:$httpPort",
            "--providers.docker=true",
            "--providers.docker.exposedbydefault=false",
            "--providers.docker.constraints=Label(`craftpanel.managed`,`true`)",
            "--api=false",
            "--log.level=$logLevel"
        )
    }

    private val log = LoggerFactory.getLogger(TraefikProvisioner::class.java)

    private val image: String get() = imageProvider()

    /** One per host, shared by all co-located agents. Override via TRAEFIK_CONTAINER_NAME. */
    val containerName: String = containerNameOverride.ifBlank { "craftpanel-traefik" }

    private val _updateAvailable = AtomicBoolean(false)

    /** True when a newer same-tag image is local and awaits an explicit planned-downtime recreate. */
    val updateAvailable: Boolean get() = _updateAvailable.get()

    /**
     * Explicit operator action: force-remove the container and provision it fresh, applying any
     * pre-pulled newer image. Never called implicitly while healthy.
     */
    fun recreateNow(): Boolean {
        runCatching {
            docker.removeContainerCmd(containerName)
                .withForce(true)
                .exec()
        }.onFailure { log.warn("Failed to remove traefik for explicit recreate: ${it.message}") }
        log.info("Explicit traefik recreate requested")
        return ensureRunning()
    }

    /**
     * Ensures Traefik exists and is running. Returns true when it was created, recreated or reused
     * from another agent (caller must reconcile network attachments); false when an existing healthy
     * container was left as-is.
     */
    fun ensureRunning(): Boolean {
        val existing = runCatching {
            docker.inspectContainerCmd(containerName)
                .exec()
        }.getOrNull()

        if (existing != null) {
            val socketGid = this.socketGid
            val drift = traefikContainerDrift(
                cmd = existing.config?.cmd.orEmpty().toList(),
                groupAdd = existing.hostConfig?.groupAdd,
                containerImage = existing.config?.image,
                expectedImage = image,
                socketGid = socketGid,
                expectedHttpPort = httpPort,
                expectedLogLevel = logLevel
            )
            if (drift.isNotEmpty()) {
                log.info("traefik drift (${drift.joinToString(", ")}) — recreating")
                runCatching {
                    docker.removeContainerCmd(existing.id)
                        .withForce(true)
                        .exec()
                }.onFailure { log.warn("Failed to remove stale traefik — continuing to recreate: ${it.message}") }
            } else if (existing.state?.running == true) {
                _updateAvailable.set(traefikImageUpdateAvailable(existing.imageId, localImageId()))
                log.debug("traefik already running (updateAvailable={})", updateAvailable)
                connectToNetwork(existing.id)
                return false
            } else {
                log.info("traefik container exists but not running — recreating")
                runCatching {
                    docker.removeContainerCmd(existing.id)
                        .withForce(true)
                        .exec()
                }.onFailure { log.warn("Failed to remove stopped traefik — continuing to recreate: ${it.message}") }
            }
        }

        _updateAvailable.set(false)
        log.info("Provisioning traefik container ($image)")
        if (updateOnStart) {
            log.info("Pulling traefik image $image")
            docker.pullImageWithRetry(withDefaultTag(image))
        } else {
            pullIfAbsent()
        }

        val exposed = ExposedPort.tcp(httpPort)
        val bindings = Ports().apply { bind(exposed, Ports.Binding.bindPort(httpPort)) }
        val hostConfig = HostConfig.newHostConfig()
            .withPortBindings(bindings)
            .withBinds(
                Bind("/var/run/docker.sock", Volume("/var/run/docker.sock"), AccessMode.ro)
            )
            .withRestartPolicy(RestartPolicy.unlessStoppedRestart())
        socketGid?.let { hostConfig.withGroupAdd(listOf(it)) }

        val args = traefikArgs(httpPort, logLevel)
        val id = try {
            docker.createContainerCmd(image)
                .withName(containerName)
                .withExposedPorts(exposed)
                .withCmd(*args.toTypedArray())
                .withHostConfig(hostConfig)
                .withLabels(mapOf(DockerLabels.MANAGED to DockerLabels.MANAGED_VALUE))
                .exec().id
        } catch (e: ConflictException) {
            var inspected: InspectContainerResponse? = null
            var attempts = 0
            while (inspected == null && attempts < 75) {
                inspected = runCatching {
                    docker.inspectContainerCmd(containerName)
                        .exec()
                }.getOrNull()
                if (inspected == null) Thread.sleep(200)
                attempts++
            }
            val container = inspected ?: throw e
            if (container.state?.running == true) {
                log.info("traefik already running (lost create race)")
                connectToNetwork(container.id)
                return true
            }
            runCatching {
                docker.startContainerCmd(container.id)
                    .exec()
            }.onFailure { if (it !is NotModifiedException) throw it }
            log.info("traefik reused after losing create race")
            connectToNetwork(container.id)
            return true
        }

        runCatching {
            docker.startContainerCmd(id)
                .exec()
        }.onFailure { e ->
            if (e is NotModifiedException) {
                connectToNetwork(id)
                log.info("traefik already started (NotModified on start)")
                return true
            }
            if (e.message?.contains("port is already allocated") == true ||
                e.message?.contains("address already in use") == true
            ) {
                val existing = findExistingTraefikOnPort(httpPort)
                if (existing != null) {
                    log.info("traefik port conflict — reusing existing container ${existing.id}")
                    connectToNetwork(existing.id)
                    return true
                }
            }
            throw e
        }
        connectToNetwork(id)
        log.info("traefik provisioned and started on TCP $httpPort")
        return true
    }

    private fun findExistingTraefikOnPort(port: Int): InspectContainerResponse? = runCatching {
        docker.listContainersCmd()
            .exec()
            .firstOrNull { c ->
                c.ports?.any { p -> p.publicPort == port } == true &&
                    c.labels?.get(DockerLabels.MANAGED) == DockerLabels.MANAGED_VALUE
            }
            ?.let { docker.inspectContainerCmd(it.id).exec() }
    }.getOrNull()

    private fun connectToNetwork(containerId: String) {
        if (networkName.isEmpty()) return
        docker.connectIfAbsent(networkName, containerId)
    }

    private fun localImageId(): String? = runCatching {
        docker.inspectImageCmd(image)
            .exec().id
    }.getOrNull()

    private var cachedSocketGid: String? = null
    private val socketGid: String?
        get() = cachedSocketGid ?: socketGidProvider()?.also { cachedSocketGid = it }

    private fun pullIfAbsent() {
        val ref = withDefaultTag(image)
        val present = runCatching {
            docker.inspectImageCmd(ref)
                .exec()
            true
        }.getOrDefault(false)
        if (!present) {
            log.info("Pulling traefik image $ref")
            docker.pullImageWithRetry(ref)
        }
    }
}

/**
 * Name of the configuration checks an existing Traefik container fails; empty when it matches the
 * agent's configured router. Pure so the drift matrix is table-testable.
 */
internal fun traefikContainerDrift(
    cmd: List<String>,
    groupAdd: List<String>?,
    containerImage: String?,
    expectedImage: String,
    socketGid: String?,
    expectedHttpPort: Int,
    expectedLogLevel: String = TraefikProvisioner.DEFAULT_LOG_LEVEL
): List<String> = buildList {
    if (cmd.none { it == "--entrypoints.bedrock.address=:$expectedHttpPort" }) add("entrypoint")
    if (cmd.none { it == "--providers.docker=true" } ||
        cmd.none { it == "--providers.docker.exposedbydefault=false" } ||
        cmd.none { it.startsWith("--providers.docker.constraints=") }
    ) {
        add("dockerProvider")
    }
    if (cmd.none { it == "--log.level=$expectedLogLevel" }) add("logLevel")
    if (socketGid != null && groupAdd?.contains(socketGid) != true) add("socketGroup")
    if (containerImage != expectedImage) add("image")
}

internal fun traefikImageUpdateAvailable(containerImageId: String?, expectedImageId: String?): Boolean =
    !containerImageId.isNullOrEmpty() && !expectedImageId.isNullOrEmpty() && containerImageId != expectedImageId
