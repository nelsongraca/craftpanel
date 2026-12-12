package io.craftpanel.master.notifications

import io.craftpanel.master.service.UnprocessableException
import io.craftpanel.master.service.repo.PushSubscriptionRepository
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

@Serializable
data class PushSubscriptionKeys(val p256dh: String, val auth: String)

@Serializable
data class PushSubscriptionRequest(val endpoint: String, val keys: PushSubscriptionKeys)

@Serializable
data class DeletePushSubscriptionRequest(val endpoint: String)

@Serializable
data class PushSubscriptionResponse(
    val id: String,
    @SerialName("user_agent") val userAgent: String?,
    @SerialName("created_at") val createdAt: String,
    @SerialName("last_seen_at") val lastSeenAt: String,
    @SerialName("failure_count") val failureCount: Int
)

@Serializable
data class PushSubscriptionsResponse(val subscriptions: List<PushSubscriptionResponse>)

@Serializable
data class VapidKeyResponse(@SerialName("public_key") val publicKey: String)

class PushSubscriptionService(private val repository: PushSubscriptionRepository) {

    fun list(userId: Uuid): List<PushSubscriptionResponse> = repository.listByUser(userId)
        .map { row ->
            PushSubscriptionResponse(
                id = row.id.toString(),
                userAgent = row.userAgent,
                createdAt = row.createdAt,
                lastSeenAt = row.lastSeenAt,
                failureCount = row.failureCount
            )
        }

    fun upsert(userId: Uuid, req: PushSubscriptionRequest, userAgent: String?) {
        if (req.endpoint.isBlank() || req.endpoint.length > 1024) throw UnprocessableException("Invalid push endpoint")
        if (!req.endpoint.startsWith("https://")) throw UnprocessableException("Push endpoint must be an https URL")
        if (req.keys.p256dh.isBlank() || req.keys.p256dh.length > 255) throw UnprocessableException("Invalid p256dh key")
        if (req.keys.auth.isBlank() || req.keys.auth.length > 255) throw UnprocessableException("Invalid auth key")
        repository.upsert(
            userId = userId,
            endpoint = req.endpoint,
            p256dh = req.keys.p256dh,
            auth = req.keys.auth,
            userAgent = userAgent?.take(512)
        )
    }

    /** Idempotent: an endpoint that no longer exists (or belongs to someone else) is simply ignored. */
    fun delete(userId: Uuid, endpoint: String) {
        repository.deleteByEndpoint(userId, endpoint)
    }
}
