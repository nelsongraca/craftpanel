package craftpanel

import org.gradle.api.Project
import java.io.File

fun dockerImageBase(project: Project, suffix: String): String {
    val registry = project.rootProject.findProperty("imageRegistry")
        ?.toString()
        ?: "ghcr.io/nelsongraca/craftpanel"
    return "$registry/$suffix"
}

fun dockerImageTag(project: Project): String =
    project.rootProject.findProperty("imageVersion")
        ?.toString() ?: "latest"

fun dockerPushEnabled(project: Project): Boolean =
    project.rootProject.findProperty("push")
        ?.toString()
        .toBoolean()

fun dockerCacheEnabled(project: Project): Boolean =
    project.rootProject.findProperty("dockerCache")
        ?.toString()
        .toBoolean()

/**
 * Target platforms for a Docker build, e.g. `-PdockerPlatforms=linux/arm64`.
 *
 * Empty means "host platform only", which is what a native build (and `--load`) needs. CI sets
 * this explicitly on each native runner so an amd64 host can never silently publish something
 * that is later labelled as arm64. Targeting a *foreign* platform needs an emulated (QEMU) or
 * remote builder — the build itself is not cross-compiled.
 */
fun dockerPlatforms(project: Project): List<String> =
    project.rootProject.findProperty("dockerPlatforms")
        ?.toString()
        ?.split(',')
        ?.map(String::trim)
        ?.filter(String::isNotEmpty)
        ?: emptyList()

/**
 * `amd64` / `arm64` of the image being built, used to keep per-architecture layer caches apart:
 * two builds sharing one `type=gha` scope evict each other's cache on every run.
 */
fun dockerArch(project: Project): String {
    dockerPlatforms(project).firstOrNull()?.let { return it.substringAfterLast('/') }
    return when (val arch = System.getProperty("os.arch")) {
        "x86_64", "amd64" -> "amd64"
        "aarch64", "arm64" -> "arm64"
        else -> arch
    }
}

/**
 * Publish each image by digest instead of by tag
 * (`--output type=image,push-by-digest=true`), recording it in [dockerMetadataFile].
 *
 * CI uses this to build a multi-arch image from native runners: each runner pushes an untagged
 * per-architecture image and a merge job stitches the digests into one manifest list with
 * `docker buildx imagetools create`. Tagging per architecture (`:1.2.3-arm64`) would leave
 * permanent, user-visible tags behind and risks the cleanup job pruning a platform manifest that
 * the merged index still references.
 */
fun dockerPushByDigestEnabled(project: Project): Boolean =
    project.rootProject.findProperty("pushByDigest")
        ?.toString()
        .toBoolean()

/** buildx `--metadata-file` target: the pushed digest lands in `containerimage.digest`. */
fun dockerMetadataFile(project: Project): File =
    project.layout.buildDirectory.file("docker-metadata.json").get().asFile

/** buildx args for [dockerPushByDigestEnabled]; `imageName` must not carry a tag. */
fun dockerDigestPushArgs(project: Project, imageName: String): List<String> =
    listOf(
        // `push=true` is required: buildx ignores push-by-digest without it. The docker driver
        // does not implement push-by-digest at all, so this needs a `docker-container` builder
        // (`docker buildx create --driver docker-container --use`, or docker/setup-buildx-action).
        "--output=type=image,push-by-digest=true,name=$imageName,push=true",
        "--metadata-file=${dockerMetadataFile(project).absolutePath}"
    )
