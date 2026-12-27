package io.craftpanel.master.routes

import io.craftpanel.master.auth.*
import io.craftpanel.master.domain.ServerStatus
import io.craftpanel.master.routes.dto.*
import io.craftpanel.master.service.*
import io.craftpanel.master.service.repo.isExpired
import io.github.smiley4.ktoropenapi.*
import io.ktor.http.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlin.time.Instant
import kotlin.uuid.Uuid

fun Route.serversRoutes(
    serverService: ServerService,
    provisioning: ServerProvisioning,
    queryService: ServerQueryService,
    lifecycleService: ServerLifecycleService,
    exposureService: ServerExposureService,
    serverHostnames: ServerHostnames,
    exportService: ExportService,
    cloneDataService: CloneDataService
) {
    authenticate(JWT_AUTH) {
        route("/api/servers") {
            get("", {
                operationId = "listServers"
                summary = "List servers"
                response {
                    code(HttpStatusCode.OK) { body<List<ServerResponse>>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val userId = call.authUserId()
                val rows = queryService.listServers(userId)
                val migratingIds = if (rows.isEmpty()) {
                    emptySet()
                } else {
                    rows.filter { queryService.isMigrating(it.id) }
                        .map { it.id }
                        .toSet()
                }
                val activeClones = cloneDataService.activeStatuses()
                call.respond(
                    rows.map { it.toResponse(serverHostnames, it.id in migratingIds, activeClones[it.id]) }
                )
            }

            post("", {
                operationId = "createServer"
                summary = "Create server"
                request { body<CreateServerRequest>() }
                response {
                    code(HttpStatusCode.Created) { body<ServerResponse>() }
                    code(HttpStatusCode.Conflict) { body<ErrorResponse>() }
                    code(HttpStatusCode.UnprocessableEntity) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                call.requirePermission(Permission.SERVER_CREATE)
                val req = call.receive<CreateServerRequest>()
                if (!req.networkId.isNullOrEmpty()) {
                    val targetNetworkId = runCatching { Uuid.parse(req.networkId) }.getOrNull()
                        ?: throw BadRequestException("Invalid network_id")
                    call.requireNetworkPermission(targetNetworkId, Permission.NETWORK_VIEW)
                }
                if (req.expiresAt != null) call.requirePermission(Permission.SERVER_EXPIRES)
                val row = provisioning.provision(
                    ServerProvisionSpec(
                        name = req.name,
                        displayName = req.displayName,
                        description = req.description,
                        nodeId = req.nodeId,
                        networkId = req.networkId,
                        serverType = req.serverType,
                        mcVersion = req.mcVersion,
                        itzgImageTag = req.itzgImageTag,
                        memoryMb = req.memoryMb,
                        cpuLimitMillicores = req.cpuLimitMillicores,
                        expiresAt = req.expiresAt,
                        customServerJar = req.customServerJar,
                        containerListenPort = req.containerListenPort,
                        containerProtocol = req.containerProtocol,
                        bedrockEnabled = req.bedrockEnabled,
                        bedrockSignallingPort = req.bedrockSignallingPort,
                        disableHealthcheck = req.disableHealthcheck,
                        forceRedownload = req.forceRedownload,
                        jvmMetricsEnabled = req.jvmMetricsEnabled
                    )
                )
                call.respond(HttpStatusCode.Created, row.toResponse(serverHostnames, false))
            }

            post("/{id}/clone", {
                operationId = "cloneServer"
                summary = "Clone a server's configuration under a new name"
                description =
                    "Copies display name, description, server type/loader, Minecraft version, environment variables, and mods/plugins. Optionally copies disk data (world/config/custom selection) as a background job; world/disk data is not copied unless data_copy is present. Node, network, resources and expiry may be overridden; omitted fields fall back to the source."
                request {
                    pathParameter<String>("id")
                    body<CloneServerRequest>()
                }
                response {
                    code(HttpStatusCode.Created) { body<ServerResponse>() }
                    code(HttpStatusCode.Conflict) { body<ErrorResponse>() }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.UnprocessableEntity) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                call.requirePermission(Permission.SERVER_CREATE)
                val sourceAuth = call.requireServerPermission(Permission.SERVER_VIEW)
                val req = call.receive<CloneServerRequest>()
                // Copying disk data reads the source's files, so it additionally needs SERVER_FILES.
                if (req.dataCopy != null) call.requireServerPermission(Permission.SERVER_FILES)
                if (!req.networkId.isNullOrEmpty()) {
                    val targetNetworkId = runCatching { Uuid.parse(req.networkId) }.getOrNull()
                        ?: throw BadRequestException("Invalid network_id")
                    call.requireNetworkPermission(targetNetworkId, Permission.NETWORK_VIEW)
                }
                if (req.expiresAt != null) call.requirePermission(Permission.SERVER_EXPIRES)
                // Expand/validate the selection before creating the server, so a bad request never
                // leaves a stray server behind.
                val selection = req.dataCopy?.let { cloneDataService.resolve(sourceAuth.serverId, it) }
                val row = provisioning.clone(
                    sourceAuth.serverId,
                    req.name,
                    req.displayName,
                    req.description,
                    memoryMb = req.memoryMb,
                    cpuLimitMillicores = req.cpuLimitMillicores,
                    nodeId = req.nodeId,
                    networkId = req.networkId,
                    expiresAt = req.expiresAt
                )
                if (selection != null) {
                    try {
                        cloneDataService.start(row.id, sourceAuth.serverId, selection)
                    } catch (e: Exception) {
                        // A job that cannot even be created (e.g. a conflicting active copy) must not
                        // leave the freshly provisioned server behind.
                        runCatching { serverService.deleteServer(row.id) }
                        throw e
                    }
                }
                call.respond(
                    HttpStatusCode.Created,
                    row.toResponse(serverHostnames, false, cloneDataService.statusFor(row.id))
                )
            }

            post("/{id}/clone-data/retry", {
                operationId = "retryCloneData"
                summary = "Retry a failed clone data copy"
                description =
                    "Re-runs the most recent data-copy job for the server with its original selection. Returns 409 while a copy is active and 404 when the server never had a data copy."
                request { pathParameter<String>("id") }
                response {
                    code(HttpStatusCode.Accepted) { body<CloneJobStatus>() }
                    code(HttpStatusCode.Conflict) { body<ErrorResponse>() }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val auth = call.requireServerPermission(Permission.SERVER_FILES)
                val sourceId = cloneDataService.latestSourceId(auth.serverId)
                    ?: throw NotFoundException("No data copy to retry for this server")
                call.requireServerPermission(sourceId, Permission.SERVER_VIEW)
                cloneDataService.retry(auth.serverId)
                val status = cloneDataService.statusFor(auth.serverId)
                    ?: throw ConflictException("Data copy is no longer running")
                call.respond(HttpStatusCode.Accepted, status)
            }

            get("/{id}", {
                operationId = "getServer"
                summary = "Get server"
                request { pathParameter<String>("id") }
                response {
                    code(HttpStatusCode.OK) { body<ServerResponse>() }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val auth = call.requireServerPermission(Permission.SERVER_VIEW)
                val row = queryService.getServer(auth.serverId)
                call.respond(
                    row.toResponse(
                        serverHostnames,
                        queryService.isMigrating(auth.serverId),
                        cloneDataService.statusFor(auth.serverId)
                    )
                )
            }

            patch("/{id}", {
                operationId = "updateServer"
                summary = "Update server"
                request {
                    pathParameter<String>("id")
                    body<UpdateServerRequest>()
                }
                response {
                    code(HttpStatusCode.NoContent) { }
                    code(HttpStatusCode.Conflict) { body<ErrorResponse>() }
                    code(HttpStatusCode.UnprocessableEntity) { body<ErrorResponse>() }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val auth = call.requireServerPermission(Permission.SERVER_CONFIGURE)
                val body = call.receive<UpdateServerRequest>()
                if (!body.networkId.isNullOrEmpty()) {
                    val targetNetworkId = runCatching { Uuid.parse(body.networkId) }.getOrNull()
                        ?: throw BadRequestException("Invalid network_id")
                    call.requireNetworkPermission(targetNetworkId, Permission.NETWORK_VIEW)
                }
                serverService.updateServer(
                    auth.serverId,
                    body.displayName,
                    body.description,
                    body.networkId,
                    body.mcVersion,
                    body.itzgImageTag,
                    customServerJar = body.customServerJar,
                    containerListenPort = body.containerListenPort,
                    containerProtocol = body.containerProtocol,
                    disableHealthcheck = body.disableHealthcheck,
                    forceRedownload = body.forceRedownload,
                    jvmMetricsEnabled = body.jvmMetricsEnabled,
                    serverType = body.serverType,
                    bedrockEnabled = body.bedrockEnabled,
                    bedrockSignallingPort = body.bedrockSignallingPort
                )
                call.respond(HttpStatusCode.NoContent)
            }

            patch("/{id}/data-dir", {
                operationId = "updateServerDataDir"
                summary = "Override the server data directory name"
                request {
                    pathParameter<String>("id")
                    body<UpdateServerDataDirRequest>()
                }
                response {
                    code(HttpStatusCode.OK) { body<ServerResponse>() }
                    code(HttpStatusCode.Conflict) { body<ErrorResponse>() }
                    code(HttpStatusCode.UnprocessableEntity) { body<ErrorResponse>() }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val auth = call.requireServerPermission(Permission.SERVER_DIR_OVERRIDE)
                val body = call.receive<UpdateServerDataDirRequest>()
                val updated = serverService.updateDataDirName(auth.serverId, body.dataDirName)
                call.respond(updated.toResponse(serverHostnames, queryService.isMigrating(updated.id)))
            }

            delete("/{id}", {
                operationId = "deleteServer"
                summary = "Delete server"
                request { pathParameter<String>("id") }
                response {
                    code(HttpStatusCode.NoContent) { }
                    code(HttpStatusCode.Conflict) { body<ErrorResponse>() }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val auth = call.requireServerPermission(Permission.SERVER_DELETE)
                serverService.deleteServer(auth.serverId)
                call.respond(HttpStatusCode.NoContent)
            }

            patch("/{id}/resources", {
                operationId = "updateServerResources"
                summary = "Update server resources"
                request {
                    pathParameter<String>("id")
                    body<PatchResourcesRequest>()
                }
                response {
                    code(HttpStatusCode.NoContent) { }
                    code(HttpStatusCode.Conflict) { body<ErrorResponse>() }
                    code(HttpStatusCode.UnprocessableEntity) { body<ErrorResponse>() }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val auth = call.requireServerPermission(Permission.SERVER_RESOURCES)
                val req = call.receive<PatchResourcesRequest>()
                serverService.updateResources(auth.serverId, req.memoryMb, req.cpuLimitMillicores, req.itzgImageTag)
                call.respond(HttpStatusCode.NoContent)
            }

            post("/{id}/start", {
                operationId = "startServer"
                summary = "Start server"
                request { pathParameter<String>("id") }
                response {
                    code(HttpStatusCode.Accepted) { body<MessageResponse>() }
                    code(HttpStatusCode.Conflict) { body<ErrorResponse>() }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.BadGateway) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val auth = call.requireServerPermission(Permission.SERVER_START)
                lifecycleService.startServer(auth.serverId)
                call.respond(HttpStatusCode.Accepted, MessageResponse("Server start initiated"))
            }

            post("/{id}/stop", {
                operationId = "stopServer"
                summary = "Stop server"
                request { pathParameter<String>("id") }
                response {
                    code(HttpStatusCode.Accepted) { body<MessageResponse>() }
                    code(HttpStatusCode.Conflict) { body<ErrorResponse>() }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.BadGateway) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val auth = call.requireServerPermission(Permission.SERVER_STOP)
                lifecycleService.stopServer(auth.serverId)
                call.respond(HttpStatusCode.Accepted, MessageResponse("Server stop initiated"))
            }

            post("/{id}/force-stop", {
                operationId = "forceStopServer"
                summary = "Force stop server (immediate container kill)"
                request { pathParameter<String>("id") }
                response {
                    code(HttpStatusCode.Accepted) { body<MessageResponse>() }
                    code(HttpStatusCode.Conflict) { body<ErrorResponse>() }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.BadGateway) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val auth = call.requireServerPermission(Permission.SERVER_FORCE_STOP)
                lifecycleService.forceStopServer(auth.serverId)
                call.respond(HttpStatusCode.Accepted, MessageResponse("Force stop initiated"))
            }

            post("/{id}/restart", {
                operationId = "restartServer"
                summary = "Restart server"
                request { pathParameter<String>("id") }
                response {
                    code(HttpStatusCode.Accepted) { body<MessageResponse>() }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.BadGateway) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val auth = call.requireServerPermission(Permission.SERVER_RESTART)
                lifecycleService.restartServer(auth.serverId)
                call.respond(HttpStatusCode.Accepted, MessageResponse("Server restart initiated"))
            }

            get("/{id}/metrics", {
                operationId = "getServerMetrics"
                summary = "Get server container metrics"
                request {
                    pathParameter<String>("id")
                    queryParameter<String>("from") { required = true }
                    queryParameter<String>("to") { required = true }
                }
                response {
                    code(HttpStatusCode.OK) { body<ContainerMetricsSeriesResponse>() }
                    code(HttpStatusCode.BadRequest) { body<ErrorResponse>() }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val auth = call.requireServerPermission(Permission.SERVER_VIEW)
                val from = call.request.queryParameters["from"]?.let {
                    runCatching { Instant.parse(it) }.getOrNull()
                } ?: return@get call.respond(HttpStatusCode.BadRequest, ErrorResponse("from required (ISO8601)"))
                val to = call.request.queryParameters["to"]?.let {
                    runCatching { Instant.parse(it) }.getOrNull()
                } ?: return@get call.respond(HttpStatusCode.BadRequest, ErrorResponse("to required (ISO8601)"))
                call.respond(queryService.getMetrics(auth.serverId, from, to))
            }

            get("/{id}/status-history", {
                operationId = "getServerStatusHistory"
                summary = "Get recent server status transitions"
                request {
                    pathParameter<String>("id")
                    queryParameter<Int>("limit") { required = false }
                }
                response {
                    code(HttpStatusCode.OK) { body<ServerStatusHistoryResponse>() }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val auth = call.requireServerPermission(Permission.SERVER_VIEW)
                val limit = call.request.queryParameters["limit"]
                    ?.toIntOrNull()
                    ?.coerceIn(1, 500)
                    ?: 50
                call.respond(queryService.getStatusHistory(auth.serverId, limit))
            }

            patch("/{id}/exposure", {
                operationId = "updateServerExposure"
                summary = "Update server exposure"
                request {
                    pathParameter<String>("id")
                    body<PatchExposureRequest>()
                }
                response {
                    code(HttpStatusCode.NoContent) { }
                    code(HttpStatusCode.UnprocessableEntity) { body<ErrorResponse>() }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val auth = call.requireServerPermission(Permission.SERVER_CONFIGURE)
                val req = call.receive<PatchExposureRequest>()
                exposureService.updateExposure(auth.serverId, req.exposedExternally, req.publicSubdomain, req.customHostname)
                call.respond(HttpStatusCode.NoContent)
            }

            patch("/{id}/expiration", {
                operationId = "updateServerExpiration"
                summary = "Update server expiration date. Once the date is reached the server can no longer be started and any running instance is stopped."
                request {
                    pathParameter<String>("id")
                    body<PatchExpirationRequest>()
                }
                response {
                    code(HttpStatusCode.NoContent) { }
                    code(HttpStatusCode.UnprocessableEntity) { body<ErrorResponse>() }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val auth = call.requireServerPermission(Permission.SERVER_EXPIRES)
                val req = call.receive<PatchExpirationRequest>()
                val row = serverService.updateExpiration(auth.serverId, req.expiresAt)
                if (row.isExpired() && ServerStatus.fromDb(row.status).isRunning) {
                    lifecycleService.stopServer(auth.serverId)
                }
                call.respond(HttpStatusCode.NoContent)
            }

            get("/{id}/export", {
                operationId = "exportServer"
                summary = "Export server configuration as JSON"
                request { pathParameter<String>("id") }
                response {
                    code(HttpStatusCode.OK) { body<ServerExportData>() }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val auth = call.requireServerPermission(Permission.SERVER_EXPORT)
                val export = exportService.exportServer(auth.serverId)
                call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"${export.name}.craftpanel.json\"")
                call.respond(export)
            }

            post("/import", {
                operationId = "importServer"
                summary = "Import a server from an exported JSON configuration"
                request { body<ImportServerRequest>() }
                response {
                    code(HttpStatusCode.Created) { body<ServerResponse>() }
                    code(HttpStatusCode.Conflict) { body<ErrorResponse>() }
                    code(HttpStatusCode.UnprocessableEntity) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val req = call.receive<ImportServerRequest>()
                call.requireServerImportPermissions(req.data)
                val nodeId = runCatching { Uuid.parse(req.nodeId) }.getOrNull()
                    ?: throw UnprocessableException("Invalid node_id")
                val networkId = req.networkId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                if (req.networkId != null && networkId == null) {
                    throw UnprocessableException("Invalid network_id")
                }
                if (networkId != null) {
                    if (!NetworkLookup.exists(networkId)) throw NotFoundException("Network not found")
                    call.requireNetworkPermission(networkId, Permission.NETWORK_VIEW)
                }
                val row = exportService.importServer(req.data, nodeId, networkId)
                call.respond(HttpStatusCode.Created, row.toResponse(serverHostnames, false))
            }

            patch("/{id}/disabled", {
                operationId = "setServerDisabled"
                summary = "Enable or disable a server. Disabling stops a running server immediately and prevents it being started until re-enabled."
                request {
                    pathParameter<String>("id")
                    body<PatchDisabledRequest>()
                }
                response {
                    code(HttpStatusCode.NoContent) { }
                    code(HttpStatusCode.UnprocessableEntity) { body<ErrorResponse>() }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val auth = call.requireServerPermission(Permission.SERVER_DISABLE)
                val req = call.receive<PatchDisabledRequest>()
                val row = serverService.updateDisabled(auth.serverId, req.disabled)
                if (req.disabled && ServerStatus.fromDb(row.status).isRunning) {
                    lifecycleService.stopServer(auth.serverId)
                }
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}
