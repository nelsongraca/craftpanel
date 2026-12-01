package io.craftpanel.agent.docker

import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.time.Instant
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

/**
 * When each image reference was last pulled successfully on this node, optionally persisted as a
 * properties file next to the agent's identity.
 *
 * Docker only exposes the image's *build* timestamp (`Image.Created`), which is months old for a
 * stable tag and says nothing about the local copy — using it as a freshness gate makes every
 * such image look permanently stale, so the agent re-pulled on every start. This record is the
 * only truthful answer to "how old is the copy on this node", and it survives agent restarts.
 *
 * [file] = null keeps the record in memory only (tests, or when the agent cannot persist state).
 */
class ImagePullTimes(private val file: Path?, private val clock: () -> Instant = Instant::now) {

    private val log = LoggerFactory.getLogger(ImagePullTimes::class.java)
    private val times = ConcurrentHashMap<String, Instant>()
    private val fileLock = Any()

    init {
        load()
    }

    fun lastPulled(image: String): Instant? = times[image]

    /** Age of the local copy recorded for [image], or null when this node never pulled it. */
    fun age(image: String): Duration? = times[image]?.let { Duration.between(it, clock()) }

    fun record(image: String) {
        times[image] = clock()
        persist()
    }

    private fun load() {
        val path = file ?: return
        if (!Files.isRegularFile(path)) return
        runCatching {
            val props = Properties()
            Files.newInputStream(path).use { props.load(it) }
            props.stringPropertyNames().forEach { image ->
                runCatching { Instant.parse(props.getProperty(image)) }
                    .onSuccess { times[image] = it }
            }
        }.onFailure { log.debug("Ignoring unreadable image pull timestamps at $path: ${it.message}") }
    }

    private fun persist() {
        val path = file ?: return
        // Converge and the refresh loop can record concurrently — one writer at a time keeps the
        // shared temp file from being clobbered mid-write.
        synchronized(fileLock) {
            runCatching {
                path.parent?.let { Files.createDirectories(it) }
                val props = Properties()
                times.forEach { (image, instant) -> props.setProperty(image, instant.toString()) }
                val tmp = path.resolveSibling("${path.fileName}.tmp")
                Files.newOutputStream(tmp).use { props.store(it, null) }
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING)
            }.onFailure { log.debug("Could not persist image pull timestamps to $path: ${it.message}") }
        }
    }
}
