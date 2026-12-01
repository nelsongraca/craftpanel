package io.craftpanel.agent.grpc.handlers

import io.craftpanel.agent.config.AgentConfig
import io.craftpanel.agent.docker.ContainerManager
import io.craftpanel.agent.docker.RsyncMigrator
import io.craftpanel.agent.grpc.AgentOutbound
import io.craftpanel.proto.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.nio.file.Files

class MigrationHandler(private val config: AgentConfig, private val containerManager: ContainerManager, private val rsyncMigrator: RsyncMigrator) {

    private val log = LoggerFactory.getLogger(MigrationHandler::class.java)

    suspend fun handlePrepareRsyncReceive(cmd: PrepareRsyncReceiveCommand, out: AgentOutbound) {
        // The agent sees the same storage at dataBasePath; create the directory here so it is
        // owned by the agent's uid. Letting Docker create the bind source instead makes it
        // root-owned and the agent can no longer manage the server's data tree.
        withContext(Dispatchers.IO) { Files.createDirectories(serverDataRoot(config.dataBasePath, cmd.serverId)) }
        // Docker resolves bind sources on the host, not inside this container — use the host path.
        val destPath = serverDataRoot(config.hostDataBasePath, cmd.serverId).toString()
        log.info("Migration ${cmd.migrationId}: preparing rsync receiver on port ${cmd.port} → $destPath")
        val rsyncImage = cmd.rsyncImage.ifEmpty { "alpine:latest" }
        runCatching {
            // Inside the try: a pull failure (image unavailable on this node) must land in the
            // same failure path as a container-start failure instead of escaping the handler.
            withContext(Dispatchers.IO) { containerManager.pullImage(rsyncImage) }
            withContext(Dispatchers.IO) {
                val password = generateRsyncPassword()
                rsyncMigrator.startReceiver(
                    migrationId = cmd.migrationId,
                    port = cmd.port,
                    destPath = destPath,
                    password = password,
                    rsyncImage = rsyncImage
                )
                password
            }
        }.onSuccess { password ->
            out.send {
                rsyncReady = rsyncReadyUpdate {
                    migrationId = cmd.migrationId
                    rsyncPassword = password
                }
            }
            log.info("Migration ${cmd.migrationId}: rsyncd ready")
        }
            .onFailure { ex ->
                log.error("Migration ${cmd.migrationId}: failed to start rsyncd", ex)
            }
    }

    suspend fun handleStartRsync(cmd: StartRsyncCommand, out: AgentOutbound) {
        // A clone reads the source server's data dir while `server_id` is the new target.
        val dataServerId = cmd.sourceServerId.ifEmpty { cmd.serverId }
        // Create the tree as the agent's uid first — see handlePrepareRsyncReceive.
        withContext(Dispatchers.IO) { Files.createDirectories(serverDataRoot(config.dataBasePath, dataServerId)) }
        // Docker resolves bind sources on the host, not inside this container — use the host path.
        val sourcePath = serverDataRoot(config.hostDataBasePath, dataServerId).toString()
        log.info("Migration ${cmd.migrationId}: starting rsync transfer (final=${cmd.isFinalPass})")
        val rsyncImage = cmd.rsyncImage.ifEmpty { "alpine:latest" }
        runCatching {
            // See handlePrepareRsyncReceive — the pull failure belongs to this step's failure path.
            withContext(Dispatchers.IO) { containerManager.pullImage(rsyncImage) }
            withContext(Dispatchers.IO) {
                rsyncMigrator.runTransfer(
                    migrationId = cmd.migrationId,
                    sourcePath = sourcePath,
                    destIp = cmd.destinationIp,
                    destPort = cmd.destinationPort,
                    password = cmd.rsyncPassword,
                    isFinalPass = cmd.isFinalPass,
                    rsyncImage = rsyncImage,
                    includePatterns = cmd.includePatternsList,
                    excludePatterns = cmd.excludePatternsList,
                    onProgress = { bytes, total, pct, phase ->
                        out.trySend {
                            rsyncProgress = rsyncProgressUpdate {
                                migrationId = cmd.migrationId
                                isFinalPass = cmd.isFinalPass
                                bytesTransferred = bytes
                                totalBytes = total
                                percentComplete = pct
                                this.phase = phase
                                recordedAt = nowTimestamp()
                            }
                        }
                    }
                )
            }
        }.onSuccess { success ->
            out.send {
                rsyncComplete = rsyncCompleteUpdate {
                    migrationId = cmd.migrationId
                    isFinalPass = cmd.isFinalPass
                    this.success = success
                    if (!success) {
                        errorMessage = "rsync exited with non-zero code"
                        errorCode = ErrorCode.INTERNAL
                    }
                    completedAt = nowTimestamp()
                }
            }
            log.info("Migration ${cmd.migrationId}: rsync transfer complete (success=$success)")
        }
            .onFailure { ex ->
                log.error("Migration ${cmd.migrationId}: rsync transfer error", ex)
                out.send {
                    rsyncComplete = rsyncCompleteUpdate {
                        migrationId = cmd.migrationId
                        isFinalPass = cmd.isFinalPass
                        success = false
                        errorMessage = ex.message ?: "Unknown error"
                        errorCode = ErrorCode.INTERNAL
                        completedAt = nowTimestamp()
                    }
                }
            }
    }

    fun handleSendRcon(cmd: SendRconCommand) {
        log.debug("RCON exec on server ${cmd.serverId}: ${cmd.command}")
        containerManager.execRconCommand(cmd.serverId, cmd.command)
    }
}
