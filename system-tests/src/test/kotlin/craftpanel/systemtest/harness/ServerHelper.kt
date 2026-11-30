package craftpanel.systemtest.harness

import com.github.dockerjava.api.DockerClient
import com.github.dockerjava.api.async.ResultCallback
import com.github.dockerjava.api.model.Frame
import com.google.gson.Gson
import craftpanel.systemtest.client.api.DefaultApi
import craftpanel.systemtest.client.model.*
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.openapitools.client.infrastructure.ClientException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds

class ServerHelper(private val api: DefaultApi) {

    private val httpClient = OkHttpClient.Builder()
        // File reads/downloads stream through the agent; give a busy agent room instead of
        // failing the assertion on OkHttp's 10s default read timeout.
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(90, TimeUnit.SECONDS)
        .build()

    suspend fun uploadFile(serverId: String, path: String, content: ByteArray, token: String) {
        withContext(Dispatchers.IO) {
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("path", path)
                .addFormDataPart("file", "file", content.toRequestBody("application/octet-stream".toMediaType()))
                .build()
            val request = Request.Builder()
                .url("${SharedStack.masterApiUrl}/api/servers/$serverId/files/upload")
                .addHeader("Authorization", "Bearer $token")
                .post(body)
                .build()
            val response = httpClient.newCall(request)
                .execute()
            response.use {
                if (!it.isSuccessful) error("Upload failed: ${it.code} ${it.body.string()}")
            }
        }
    }

    /**
     * Uploads [files] (relative path → bytes) in one batch request. The relative path is sent as
     * the multipart filename, which is how the master learns the destination of each file.
     */
    suspend fun uploadFiles(serverId: String, directory: String, files: Map<String, ByteArray>, token: String): BatchUploadResponse = withContext(Dispatchers.IO) {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
        files.forEach { (relativePath, content) ->
            body.addFormDataPart("files", relativePath, content.toRequestBody("application/octet-stream".toMediaType()))
        }
        val encodedDirectory = URLEncoder.encode(directory, "UTF-8")
        val request = Request.Builder()
            .url("${SharedStack.masterApiUrl}/api/servers/$serverId/files/upload-batch?path=$encodedDirectory")
            .addHeader("Authorization", "Bearer $token")
            .post(body.build())
            .build()
        httpClient.newCall(request)
            .execute()
            .use { response ->
                val responseBody = response.body.string()
                if (!response.isSuccessful) error("Batch upload failed: ${response.code} $responseBody")
                Gson().fromJson(responseBody, BatchUploadResponse::class.java)
            }
    }

    suspend fun createTestServer(
        nodeId: String,
        memoryMb: Int = 512,
        cpuLimitMillicores: Int = 0,
        networkId: String? = null,
        jvmMetricsEnabled: Boolean? = null,
        serverType: ServerType = ServerType.PAPER
    ): String {
        val response = api.createServer(
            CreateServerRequest(
                name = "test-${System.currentTimeMillis()}-${Random.nextInt(100000)}",
                nodeId = nodeId,
                serverType = serverType,
                mcVersion = "1.21.4",
                itzgImageTag = "latest",
                memoryMb = memoryMb,
                cpuLimitMillicores = cpuLimitMillicores,
                networkId = networkId,
                jvmMetricsEnabled = jvmMetricsEnabled
            )
        )
        return response.id
    }

    suspend fun awaitStatus(id: String, status: ServerStatus, timeoutMs: Long = 120_000): ServerResponse {
        var lastResponse: ServerResponse? = null
        val result = pollUntilNotNull(timeoutMs) {
            api.getServer(id)
                .also { lastResponse = it }
                .takeIf { it.status == status }
        }
        return result ?: error(
            "Server $id did not reach status $status within ${timeoutMs}ms. " +
                "Last status: ${lastResponse?.status ?: "none"}"
        )
    }

    suspend fun awaitContainerLog(containerName: String, substring: String, docker: DockerClient, timeoutMs: Long = 15_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var interval = 100L
        while (System.currentTimeMillis() < deadline) {
            val logs = StringBuilder()
            runCatching {
                docker.logContainerCmd(containerName)
                    .withStdOut(true)
                    .withStdErr(true)
                    .withTail(100)
                    .exec(object : ResultCallback.Adapter<Frame>() {
                        override fun onNext(frame: Frame) {
                            logs.append(String(frame.payload))
                        }
                    })
                    .awaitCompletion()
            }
            if (substring in logs) return
            val jitter = Random.nextLong(-(interval / 5), interval / 5 + 1)
            delay((interval + jitter).coerceAtLeast(50).milliseconds)
            interval = (interval * 1.5).toLong()
                .coerceAtMost(1000)
        }
    }

    suspend fun awaitPlayerCount(id: String, expected: Int, timeoutMs: Long = 90_000): ServerResponse {
        var lastResponse: ServerResponse? = null
        val result = pollUntilNotNull(timeoutMs) {
            api.getServer(id)
                .also { lastResponse = it }
                .takeIf { it.lastPlayerCount == expected }
        }
        return result ?: error(
            "Server $id did not reach lastPlayerCount=$expected within ${timeoutMs}ms. " +
                "Last count: ${lastResponse?.lastPlayerCount ?: "none"}"
        )
    }

    suspend fun awaitBackupCompleted(serverId: String, backupId: String, timeoutMs: Long = 60_000) {
        pollUntilNotNull(timeoutMs) {
            api.listBackups(serverId)
                .getOrDefault("backups", emptyList())
                .firstOrNull { it.id == backupId && it.status in setOf(BackupStatus.COMPLETED, BackupStatus.FAILED) }
        } ?: error("Backup $backupId did not complete within ${timeoutMs}ms")
    }

    suspend fun readFile(serverId: String, path: String, token: String): ByteArray {
        val request = okhttp3.Request.Builder()
            .url("${SharedStack.masterApiUrl}/api/servers/$serverId/files/download?path=${URLEncoder.encode(path, "UTF-8")}")
            .addHeader("Authorization", "Bearer $token")
            .get()
            .build()

        val response = this.httpClient.newCall(request).execute()
        response.use {
            if (!it.isSuccessful) error("Read file failed: ${it.code} ${it.body.string()}")
            return it.body.bytes()
        }
    }

    suspend fun awaitMigrationTerminal(migrationId: String, timeoutMs: Long = 180_000): MigrationResponse = pollUntilNotNull(timeoutMs) {
        api.getMigration(migrationId)
            .takeIf { it.status == MigrationStatus.COMPLETED || it.status == MigrationStatus.FAILED }
    } ?: error("Migration $migrationId did not reach terminal state within ${timeoutMs}ms")

    // Must exceed the agent's graceful-stop timeout (ConvergenceLoop.DEFAULT_STOP_TIMEOUT = 45s):
    // otherwise a container that only exits on the post-command SIGKILL is still STOPPING when
    // the wait expires, and callers assert STOPPED against a STOPPING status.
    suspend fun awaitStoppedOrGone(id: String, timeoutMs: Long = 60_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var interval = 100L
        var lastStatus: ServerStatus? = null
        while (System.currentTimeMillis() < deadline) {
            val result = runCatching { api.getServer(id) }
            when {
                result.exceptionOrNull() is ClientException &&
                    (result.exceptionOrNull() as ClientException).statusCode == 404 -> return

                result.getOrNull()?.status.also { lastStatus = it } == ServerStatus.STOPPED -> return
            }
            val jitter = Random.nextLong(-(interval / 5), interval / 5 + 1)
            delay((interval + jitter).coerceAtLeast(50).milliseconds)
            interval = (interval * 1.5).toLong()
                .coerceAtMost(1000)
        }
        println("[cleanup] Server $id did not stop within ${timeoutMs}ms (last status: ${lastStatus ?: "none"})")
    }

    /**
     * Clones [sourceId] to a new server, optionally copying disk data. Returns the clone's response.
     */
    suspend fun cloneServer(sourceId: String, nodeId: String, dataCopy: CloneDataCopy? = null): ServerResponse {
        val request = CloneServerRequest(
            name = "clone-${System.currentTimeMillis()}-${Random.nextInt(100000)}",
            nodeId = nodeId,
            dataCopy = dataCopy
        )
        return api.cloneServer(sourceId, request)
    }

    /** Waits until the server's clone job reports [status] (RUNNING | COMPLETED | FAILED). */
    suspend fun awaitCloneJobStatus(serverId: String, status: String, timeoutMs: Long = 30_000): CloneJobStatus = pollUntilNotNull(timeoutMs) {
        api.getServer(serverId).cloneJob?.takeIf { it.status == status }
    } ?: error("Server $serverId did not reach clone job status $status within ${timeoutMs}ms")
}
