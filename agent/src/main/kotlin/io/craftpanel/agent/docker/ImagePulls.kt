package io.craftpanel.agent.docker

import com.github.dockerjava.api.DockerClient
import com.github.dockerjava.api.command.PullImageResultCallback
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("io.craftpanel.agent.docker.ImagePulls")

/** Total pull attempts per call: the first try plus one retry. */
internal const val PULL_ATTEMPTS = 2

/** Pause between pull attempts — long enough for a flaky registry edge to recover. */
internal const val PULL_RETRY_DELAY_MS = 2_000L

/**
 * Returns [image] with an explicit `:latest` tag when it carries neither a tag nor a digest.
 *
 * The daemon's `POST /images/create` takes the tag as a *separate* query parameter, and
 * docker-java passes the reference through verbatim without defaulting it. An untagged
 * reference therefore becomes `?fromImage=alpine`, which the daemon resolves to a schema-1
 * manifest that modern engines reject with:
 *
 *     unsupported manifest media type and no default available:
 *     application/vnd.docker.distribution.manifest.v1+prettyjws
 *
 * `docker pull alpine` works because the CLI always sends `tag=latest`. Only the last path
 * segment is inspected, so a registry port (`localhost:5000/foo`) is not mistaken for a tag.
 */
internal fun withDefaultTag(image: String): String = when {
    image.contains('@') -> image
    image.substringAfterLast('/').contains(':') -> image
    else -> "$image:latest"
}

/**
 * Pulls [image] (a resolved reference), retrying once. Throws the final failure with the first
 * one attached as `suppressed`, so a one-off registry error does not fail a start or a migration.
 */
internal fun DockerClient.pullImageWithRetry(image: String, retryDelayMs: Long = PULL_RETRY_DELAY_MS) {
    var firstFailure: Exception? = null
    for (attempt in 1..PULL_ATTEMPTS) {
        try {
            pullImageCmd(image)
                .exec(PullImageResultCallback())
                .awaitCompletion()
            return
        } catch (ex: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ex
        } catch (ex: Exception) {
            val previous = firstFailure
            if (previous == null && attempt < PULL_ATTEMPTS) {
                firstFailure = ex
                log.warn("Pull of $image failed (attempt $attempt/$PULL_ATTEMPTS): ${ex.message} — retrying in ${retryDelayMs}ms")
                if (retryDelayMs > 0) Thread.sleep(retryDelayMs)
            } else {
                if (previous != null) ex.addSuppressed(previous)
                throw ex
            }
        }
    }
}
