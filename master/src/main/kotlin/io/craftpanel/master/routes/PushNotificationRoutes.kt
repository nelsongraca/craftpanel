package io.craftpanel.master.routes

import io.craftpanel.master.auth.JWT_AUTH
import io.craftpanel.master.auth.authUserId
import io.craftpanel.master.notifications.*
import io.github.smiley4.ktoropenapi.*
import io.ktor.http.*
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

fun Route.pushNotificationRoutes(service: PushSubscriptionService, vapidKeyProvider: VapidKeyProvider) {
    authenticate(JWT_AUTH) {
        route("/api/notifications/push") {
            get("/key", {
                operationId = "getPushVapidKey"
                summary = "Get the VAPID public key used to create push subscriptions"
                response {
                    code(HttpStatusCode.OK) { body<VapidKeyResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                call.respond(VapidKeyResponse(vapidKeyProvider.keys().publicKey))
            }

            get("/subscriptions", {
                operationId = "listPushSubscriptions"
                summary = "List the current user's push subscriptions"
                response {
                    code(HttpStatusCode.OK) { body<PushSubscriptionsResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                call.respond(PushSubscriptionsResponse(service.list(call.authUserId())))
            }

            post("/subscriptions", {
                operationId = "subscribeToPush"
                summary = "Register or refresh a browser push subscription"
                request { body<PushSubscriptionRequest>() }
                response {
                    code(HttpStatusCode.NoContent) { }
                    code(HttpStatusCode.UnprocessableEntity) { body<ErrorResponse>() }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val userId = call.authUserId()
                val agent = call.request.headers[HttpHeaders.UserAgent]
                service.upsert(userId, call.receive<PushSubscriptionRequest>(), agent)
                call.respond(HttpStatusCode.NoContent)
            }

            delete("/subscriptions", {
                operationId = "unsubscribeFromPush"
                summary = "Remove a browser push subscription"
                request { body<DeletePushSubscriptionRequest>() }
                response {
                    code(HttpStatusCode.NoContent) { }
                    code(HttpStatusCode.Unauthorized) { body<ErrorResponse>() }
                }
            }) {
                val userId = call.authUserId()
                service.delete(userId, call.receive<DeletePushSubscriptionRequest>().endpoint)
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}
