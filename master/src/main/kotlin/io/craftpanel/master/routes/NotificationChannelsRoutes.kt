package io.craftpanel.master.routes

import io.craftpanel.master.auth.*
import io.craftpanel.master.notifications.*
import io.craftpanel.master.service.BadRequestException
import io.github.smiley4.ktoropenapi.*
import io.ktor.http.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlin.uuid.Uuid

fun Route.notificationChannelRoutes(service: NotificationChannelService) {
    authenticate(JWT_AUTH) {
        route("/api/networks/{id}/notification-channels") {
            get("", {
                operationId = "listNotificationChannels"
                summary = "List a network's outbound alert channels"
                request { pathParameter<String>("id") }
                response {
                    code(HttpStatusCode.OK) { body<NotificationChannelsResponse>() }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val networkId = call.requireNetworkPermission(Permission.NETWORK_CONFIGURE)
                call.respond(NotificationChannelsResponse(service.list(networkId)))
            }

            post("", {
                operationId = "createNotificationChannel"
                summary = "Create an outbound alert channel for a network"
                request {
                    pathParameter<String>("id")
                    body<CreateNotificationChannelRequest>()
                }
                response {
                    code(HttpStatusCode.Created) { body<NotificationChannelResponse>() }
                    code(HttpStatusCode.Conflict) { body<ErrorResponse>() }
                    code(HttpStatusCode.UnprocessableEntity) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val networkId = call.requireNetworkPermission(Permission.NETWORK_CONFIGURE)
                call.respond(HttpStatusCode.Created, service.create(networkId, call.receive<CreateNotificationChannelRequest>()))
            }

            patch("/{channelId}", {
                operationId = "updateNotificationChannel"
                summary = "Update an outbound alert channel"
                request {
                    pathParameter<String>("id")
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
                val networkId = call.requireNetworkPermission(Permission.NETWORK_CONFIGURE)
                val channelId = call.requireChannelId()
                call.respond(service.update(networkId, channelId, call.receive<UpdateNotificationChannelRequest>()))
            }

            delete("/{channelId}", {
                operationId = "deleteNotificationChannel"
                summary = "Delete an outbound alert channel"
                request {
                    pathParameter<String>("id")
                    pathParameter<String>("channelId")
                }
                response {
                    code(HttpStatusCode.NoContent) { }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val networkId = call.requireNetworkPermission(Permission.NETWORK_CONFIGURE)
                service.delete(networkId, call.requireChannelId())
                call.respond(HttpStatusCode.NoContent)
            }

            post("/{channelId}/test", {
                operationId = "testNotificationChannel"
                summary = "Send a test notification through a channel"
                request {
                    pathParameter<String>("id")
                    pathParameter<String>("channelId")
                }
                response {
                    code(HttpStatusCode.OK) { body<NotificationChannelTestResponse>() }
                    code(HttpStatusCode.NotFound) { body<ErrorResponse>() }
                    code(HttpStatusCode.Forbidden) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val networkId = call.requireNetworkPermission(Permission.NETWORK_CONFIGURE)
                call.respond(service.test(networkId, call.requireChannelId()))
            }
        }
    }
}

private fun io.ktor.server.application.ApplicationCall.requireChannelId(): Uuid = parameters["channelId"]
    ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
    ?: throw BadRequestException("Invalid channel ID")
