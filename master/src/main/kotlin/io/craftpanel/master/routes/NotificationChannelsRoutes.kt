package io.craftpanel.master.routes

import io.craftpanel.master.auth.JWT_AUTH
import io.craftpanel.master.auth.ScopeType
import io.craftpanel.master.auth.authUserId
import io.craftpanel.master.notifications.*
import io.craftpanel.master.service.BadRequestException
import io.craftpanel.master.service.UnprocessableException
import io.github.smiley4.ktoropenapi.*
import io.ktor.http.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlin.uuid.Uuid

fun Route.notificationChannelRoutes(service: NotificationChannelService) {
    authenticate(JWT_AUTH) {
        route("/api/notification-channels") {
            get("", {
                operationId = "listNotificationChannels"
                summary = "List notification channels the caller can manage"
                response {
                    code(HttpStatusCode.OK) { body<NotificationChannelsResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                call.respond(NotificationChannelsResponse(service.listManageable(call.authUserId())))
            }

            get("/scopes", {
                operationId = "listNotificationChannelScopes"
                summary = "List the scopes the caller can create notification channels for"
                response {
                    code(HttpStatusCode.OK) { body<NotificationChannelScopesResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                call.respond(service.listScopes(call.authUserId()))
            }

            get("/attachable", {
                operationId = "listAttachableNotificationChannels"
                summary = "List channels that can be attached to an alert threshold"
                request {
                    queryParameter<String>("scope_type") { description = "SERVER or NODE" }
                    queryParameter<String>("scope_id") { description = "Server or node UUID" }
                }
                response {
                    code(HttpStatusCode.OK) { body<NotificationChannelAttachablesResponse>() }
                    code(HttpStatusCode.BadRequest) { body<ErrorResponse>() }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val scopeType = call.request.queryParameters["scope_type"]
                    ?.let { runCatching { ScopeType.valueOf(it.uppercase()) }.getOrNull() }
                    ?: throw UnprocessableException("scope_type must be SERVER or NODE")
                if (scopeType != ScopeType.SERVER && scopeType != ScopeType.NODE) {
                    throw UnprocessableException("scope_type must be SERVER or NODE")
                }
                val scopeId = call.request.queryParameters["scope_id"]
                    ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                    ?: throw BadRequestException("Invalid scope_id")
                call.respond(NotificationChannelAttachablesResponse(service.listAttachable(call.authUserId(), scopeType, scopeId)))
            }

            post("", {
                operationId = "createNotificationChannel"
                summary = "Create a notification channel"
                request { body<CreateNotificationChannelRequest>() }
                response {
                    code(HttpStatusCode.Created) { body<NotificationChannelResponse>() }
                    code(HttpStatusCode.Conflict) { body<ErrorResponse>() }
                    code(HttpStatusCode.UnprocessableEntity) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val req = call.receive<CreateNotificationChannelRequest>()
                call.respond(HttpStatusCode.Created, service.create(call.authUserId(), req))
            }

            patch("/{channelId}", {
                operationId = "updateNotificationChannel"
                summary = "Update a notification channel"
                request {
                    pathParameter<String>("channelId")
                    body<UpdateNotificationChannelRequest>()
                }
                response {
                    code(HttpStatusCode.OK) { body<NotificationChannelResponse>() }
                    code(HttpStatusCode.Conflict) { body<ErrorResponse>() }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.UnprocessableEntity) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                call.respond(service.update(call.authUserId(), call.requireChannelId(), call.receive<UpdateNotificationChannelRequest>()))
            }

            delete("/{channelId}", {
                operationId = "deleteNotificationChannel"
                summary = "Delete a notification channel"
                request { pathParameter<String>("channelId") }
                response {
                    code(HttpStatusCode.NoContent) { }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                service.delete(call.authUserId(), call.requireChannelId())
                call.respond(HttpStatusCode.NoContent)
            }

            post("/{channelId}/test", {
                operationId = "testNotificationChannel"
                summary = "Send a test notification through a channel"
                request { pathParameter<String>("channelId") }
                response {
                    code(HttpStatusCode.OK) { body<NotificationChannelTestResponse>() }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                call.respond(service.test(call.authUserId(), call.requireChannelId()))
            }
        }
    }
}

private fun io.ktor.server.application.ApplicationCall.requireChannelId(): Uuid = parameters["channelId"]
    ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
    ?: throw BadRequestException("Invalid channel ID")
