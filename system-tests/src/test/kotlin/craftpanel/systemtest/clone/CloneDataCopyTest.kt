package craftpanel.systemtest.clone

import craftpanel.systemtest.client.model.*
import craftpanel.systemtest.harness.BaseSystemTest
import craftpanel.systemtest.harness.pollUntilNotNull
import io.kotest.core.annotation.Tags
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.openapitools.client.infrastructure.ClientException
/**
 * Clone data copy: `data_copy` runs the disk half of a clone as a background rsync job while the
 * server row exists immediately. The world is only ever present when the selection includes it.
 */
@Tags("Clone")
class CloneDataCopyTest : BaseSystemTest() {

    init {

        context("clone data copy") {

            should("copy all data including the world") {
                val sourceId = helper.createTestServer(nodeId)
                helper.awaitStoppedOrGone(sourceId)

                val worldPath = "/world/world.dat"
                val configPath = "/server.properties"
                val worldContent = ByteArray(1024) { it.toByte() }
                val configContent = "level-name=world\n".toByteArray()
                helper.uploadFile(sourceId, worldPath, worldContent, authHelper.token)
                helper.uploadFile(sourceId, configPath, configContent, authHelper.token)

                val clone = helper.cloneServer(sourceId, nodeId, CloneDataCopy(mode = "all"))
                val cloneId = clone.id
                clone.cloneJob.shouldNotBe(null)
                helper.awaitCloneJobStatus(cloneId, "COMPLETED", 120_000)

                helper.readFile(cloneId, worldPath, authHelper.token) shouldBe worldContent
                helper.readFile(cloneId, configPath, authHelper.token) shouldBe configContent
            }

            should("copy configuration only, leaving the world behind") {
                val sourceId = helper.createTestServer(nodeId)
                helper.awaitStoppedOrGone(sourceId)

                val worldPath = "/world/world.dat"
                val configPath = "/server.properties"
                val configContent = "level-name=world\n".toByteArray()
                helper.uploadFile(sourceId, worldPath, ByteArray(1024), authHelper.token)
                helper.uploadFile(sourceId, configPath, configContent, authHelper.token)

                val cloneId = helper.cloneServer(sourceId, nodeId, CloneDataCopy(mode = "config")).id
                helper.awaitCloneJobStatus(cloneId, "COMPLETED", 120_000)

                helper.readFile(cloneId, configPath, authHelper.token) shouldBe configContent
                val missing = runCatching {
                    helper.readFile(cloneId, worldPath, authHelper.token)
                }.exceptionOrNull()
                missing.shouldNotBe(null)
            }

            should("honour custom exclude patterns") {
                val sourceId = helper.createTestServer(nodeId)
                helper.awaitStoppedOrGone(sourceId)

                val worldPath = "/world/world.dat"
                val logPath = "/logs/latest.log"
                val configPath = "/server.properties"
                helper.uploadFile(sourceId, worldPath, ByteArray(16), authHelper.token)
                helper.uploadFile(sourceId, logPath, "log content".toByteArray(), authHelper.token)
                helper.uploadFile(sourceId, configPath, "config content".toByteArray(), authHelper.token)

                val cloneId = helper.cloneServer(
                    sourceId,
                    nodeId,
                    CloneDataCopy(mode = "custom", exclude = listOf("/logs/"))
                ).id
                helper.awaitCloneJobStatus(cloneId, "COMPLETED", 120_000)

                helper.readFile(cloneId, worldPath, authHelper.token)
                helper.readFile(cloneId, configPath, authHelper.token)
                val missing = runCatching {
                    helper.readFile(cloneId, logPath, authHelper.token)
                }.exceptionOrNull()
                missing.shouldNotBe(null)
            }

            should("refuse to start the clone while a copy is active") {
                val sourceId = helper.createTestServer(nodeId)
                val cloneId = helper.cloneServer(sourceId, nodeId, CloneDataCopy(mode = "all")).id

                helper.awaitCloneJobStatus(cloneId, "RUNNING")

                val exception = runCatching { api.startServer(cloneId) }.exceptionOrNull()
                (exception as? ClientException)?.statusCode shouldBe 409

                // Wait for the job to settle so the server row can be deleted cleanly.
                pollUntilNotNull(120_000) {
                    api.getServer(cloneId).cloneJob?.takeIf { it.status != "RUNNING" }
                } ?: error("Clone job did not settle")
            }

            should("return 404 when retrying a server that never had a copy") {
                val serverId = helper.createTestServer(nodeId)
                helper.awaitStoppedOrGone(serverId)

                val exception = runCatching { api.retryCloneData(serverId) }.exceptionOrNull()
                (exception as? ClientException)?.statusCode shouldBe 404
            }

            should("delete cancels an active copy and removes the server") {
                val sourceId = helper.createTestServer(nodeId)
                val cloneId = helper.cloneServer(sourceId, nodeId, CloneDataCopy(mode = "all")).id

                helper.awaitCloneJobStatus(cloneId, "RUNNING")

                api.deleteServer(cloneId)

                val exception = runCatching { api.getServer(cloneId) }.exceptionOrNull()
                (exception as? ClientException)?.statusCode shouldBe 404
            }
        }
    }
}
