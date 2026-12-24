package io.craftpanel.master.routes

import io.craftpanel.master.auth.*
import io.craftpanel.master.service.*
import io.github.smiley4.ktoropenapi.*
import io.ktor.http.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

@Serializable
data class AlertThresholdsResponse(val thresholds: List<AlertThresholdResponse>)

@Serializable
data class AlertEventsListResponse(val events: List<AlertEventResponse>)

fun Route.alertsRoutes(alertService: AlertService) {
    authenticate(JWT_AUTH) {
        route("/api/alerts") {
            get("/thresholds", {
                operationId = "listAlertThresholds"
                summary = "List alert thresholds visible to the caller"
                response {
                    code(HttpStatusCode.OK) { body<AlertThresholdsResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                }
            }) {
                val scopeType = call.request.queryParameters["scope_type"]
                val scopeId = call.request.queryParameters["scope_id"]
                    ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                call.respond(
                    AlertThresholdsResponse(
                        alertService.listThresholds(call.authUserId(), scopeType, scopeId)
                    )
                )
            }

            post("/thresholds", {
                operationId = "createAlertThreshold"
                summary = "Create an alert threshold"
                request { body<CreateAlertThresholdRequest>() }
                response {
                    code(HttpStatusCode.Created) { body<AlertThresholdResponse>() }
                    code(HttpStatusCode.UnprocessableEntity) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                }
            }) {
                val req = call.receive<CreateAlertThresholdRequest>()
                call.respond(HttpStatusCode.Created, alertService.createThreshold(call.authUserId(), req))
            }

            patch("/thresholds/{id}", {
                operationId = "updateAlertThreshold"
                summary = "Update an alert threshold's metric, trigger, and optionally attached channels"
                request {
                    pathParameter<String>("id")
                    body<UpdateAlertThresholdRequest>()
                }
                response {
                    code(HttpStatusCode.OK) { body<AlertThresholdResponse>() }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.UnprocessableEntity) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                }
            }) {
                val id = call.parameters["id"]
                    ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                    ?: return@patch call.respond(HttpStatusCode.BadRequest, ErrorResponse("Invalid threshold ID"))
                call.respond(alertService.updateThreshold(call.authUserId(), id, call.receive<UpdateAlertThresholdRequest>()))
            }

            patch("/thresholds/{id}/channels", {
                operationId = "updateAlertThresholdChannels"
                summary = "Replace the notification channels attached to an alert threshold"
                request {
                    pathParameter<String>("id")
                    body<UpdateAlertThresholdChannelsRequest>()
                }
                response {
                    code(HttpStatusCode.OK) { body<AlertThresholdResponse>() }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.UnprocessableEntity) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                }
            }) {
                val id = call.parameters["id"]
                    ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                    ?: return@patch call.respond(HttpStatusCode.BadRequest, ErrorResponse("Invalid threshold ID"))
                call.respond(alertService.updateThresholdChannels(call.authUserId(), id, call.receive<UpdateAlertThresholdChannelsRequest>()))
            }

            delete("/thresholds/{id}", {
                operationId = "deleteAlertThreshold"
                summary = "Delete an alert threshold"
                request { pathParameter<String>("id") }
                response {
                    code(HttpStatusCode.NoContent) { }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                }
            }) {
                val id = call.parameters["id"]
                    ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                    ?: return@delete call.respond(HttpStatusCode.BadRequest, ErrorResponse("Invalid threshold ID"))
                alertService.deleteThreshold(call.authUserId(), id)
                call.respond(HttpStatusCode.NoContent)
            }

            get("/events", {
                operationId = "listAlertEvents"
                summary = "List alert events visible to the caller"
                response {
                    code(HttpStatusCode.OK) { body<AlertEventsListResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                }
            }) {
                val scopeType = call.request.queryParameters["scope_type"]
                val scopeId = call.request.queryParameters["scope_id"]
                    ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                val activeOnly = call.request.queryParameters["active_only"] == "true"
                call.respond(
                    AlertEventsListResponse(
                        alertService.listEvents(call.authUserId(), scopeType, scopeId, activeOnly)
                    )
                )
            }

            get("/scopes", {
                operationId = "listAlertScopes"
                summary = "List the nodes and servers the caller can configure alerts for"
                response {
                    code(HttpStatusCode.OK) { body<AlertScopeTargetsResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                }
            }) {
                call.respond(alertService.listScopes(call.authUserId()))
            }
        }
    }
}
