package io.craftpanel.master.routes

import io.craftpanel.master.auth.Permission
import io.craftpanel.master.auth.requirePermission
import io.craftpanel.master.routes.dto.ServerExportData
import io.github.smiley4.ktoropenapi.config.ResponseConfig
import io.ktor.http.ContentType
import io.ktor.server.application.*
import io.ktor.server.response.respondBytesWriter
import io.ktor.utils.io.writeFully
import io.swagger.v3.oas.models.media.Schema
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class ErrorResponse(val message: String)

@Serializable
data class MessageResponse(val message: String)

@Serializable
data class NodeKeyResponse(@SerialName("node_key") val nodeKey: String)

/**
 * Streams [flow]'s chunks straight to the response channel as they arrive, instead of
 * buffering the whole payload into memory. Response is committed as [ContentType.Application.OctetStream].
 */
suspend fun ApplicationCall.respondBinaryFlow(flow: Flow<ByteArray>) {
    respondBytesWriter(contentType = ContentType.Application.OctetStream) {
        flow.collect { chunk -> writeFully(chunk) }
    }
}

/** OpenAPI doc-block response body for an endpoint whose handler calls [respondBinaryFlow]. */
fun ResponseConfig.binaryFileBody(mediaType: ContentType = ContentType.Application.OctetStream) {
    body(
        Schema<Any>().apply {
            type = "string"
            format = "binary"
        }
    ) {
        mediaTypes = listOf(mediaType)
    }
}

/**
 * OpenAPI schema for a multipart part carrying a single binary file.
 * Using an explicit schema (instead of `ByteArray`) stops the generator from describing
 * the part as an array of integers, so clients see `Blob | File`.
 */
fun binaryFileSchema(): Schema<Any> = Schema<Any>().apply {
    type = "string"
    // The spec is OpenAPI 3.1, whose serializer ignores the singular `type` field and
    // writes `types` instead. Set both so readers of either field agree.
    types = setOf("string")
    format = "binary"
}

/** OpenAPI schema for a multipart part carrying any number of binary files (`files[]`). */
fun binaryFileArraySchema(): Schema<Any> = Schema<Any>().apply {
    type = "array"
    types = setOf("array")
    items = binaryFileSchema()
}

/**
 * Permissions required to import a single exported server configuration. Import always creates
 * and configures a server, and additionally needs the feature permission for any embedded expiry,
 * mods or backup schedule so an import cannot bypass the normal permission gates.
 */
fun ApplicationCall.requireServerImportPermissions(data: ServerExportData) {
    requirePermission(Permission.SERVER_CREATE)
    requirePermission(Permission.SERVER_CONFIGURE)
    if (data.expiresAt != null) requirePermission(Permission.SERVER_EXPIRES)
    if (!data.mods.isNullOrEmpty()) requirePermission(Permission.SERVER_MODS)
    if (data.backupSchedule != null) requirePermission(Permission.SERVER_BACKUP)
}
