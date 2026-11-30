package io.craftpanel.agent.grpc

import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Apparent size of a directory tree — the sum of every regular file's length.
 *
 * This is deliberately **not** allocated (`du -s`) size. The JDK exposes no `st_blocks` through
 * any attribute view (the `unix` view omits it), so allocated size would need a native call or
 * shelling out to `du`, neither of which belongs in the agent. Apparent size is
 * filesystem-independent, equals what `du -sb` prints, and never reports a sparse file as free.
 *
 * Symlinks are not followed (a server data directory may contain them; counting a link's target
 * would double-count data and could escape the tree). Hardlinks are counted once, matching `du`
 * with its default link handling — only files that actually have extra links pay for the bookkeeping.
 */
internal object DirectoryUsage {

    private val log = LoggerFactory.getLogger(DirectoryUsage::class.java)

    /**
     * Returns the apparent size of [root] in bytes, or null when [root] is not a readable
     * directory or the walk was cancelled (a partial sum must never be reported as a measurement).
     * Individual unreadable entries are skipped.
     */
    fun apparentBytes(root: Path, isCancelled: () -> Boolean = { false }): Long? {
        if (!Files.isDirectory(root)) {
            // Normal for a server that has never started; also the first clue when the configured
            // data base path is wrong for this filesystem namespace (host path vs container path).
            log.debug("Data directory {} is not a directory — skipping", root)
            return null
        }
        // Follow a symlinked *root* (an admin may point a server directory at another disk) while
        // still refusing to follow links inside the tree.
        val base = runCatching { root.toRealPath() }
            .getOrElse {
                log.debug("Data directory {} is not resolvable: {}", root, it.message)
                return null
            }

        var total = 0L
        var cancelled = false
        // Only hardlinked files are tracked, so the set stays empty for ordinary data directories.
        val seenLinks = HashSet<Any>()

        Files.walkFileTree(
            base,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (isCancelled()) {
                        cancelled = true
                        return FileVisitResult.TERMINATE
                    }
                    if (!attrs.isRegularFile) return FileVisitResult.CONTINUE
                    if (isAlreadyCountedLink(file, attrs, seenLinks)) return FileVisitResult.CONTINUE
                    total += attrs.size()
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    log.debug("Skipping unreadable path {}: {}", file, exc.message)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path?, exc: IOException?): FileVisitResult {
                    // A directory whose entries could not be listed still yields a usable partial
                    // total — the alternative is dropping the whole sample over one bad inode.
                    if (exc != null) log.debug("Skipping unreadable directory {}: {}", dir, exc.message)
                    return FileVisitResult.CONTINUE
                }
            }
        )

        return if (cancelled) null else total
    }

    /**
     * True when [file] has been seen before through another hard link. `nlink` is read only as an
     * extra attribute of an entry we already stat'ed; when the platform does not expose it, the
     * file is counted normally (duplicate links were already counted by the walk in that case).
     */
    private fun isAlreadyCountedLink(file: Path, attrs: BasicFileAttributes, seen: MutableSet<Any>): Boolean {
        val links = runCatching { (Files.getAttribute(file, "unix:nlink") as? Number)?.toLong() }
            .getOrNull()
            ?: return false
        if (links <= 1) return false
        val key = attrs.fileKey() ?: file.toAbsolutePath().toString()
        return !seen.add(key)
    }
}
