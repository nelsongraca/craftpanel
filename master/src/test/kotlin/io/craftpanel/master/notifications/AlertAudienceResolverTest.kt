package io.craftpanel.master.notifications

import io.craftpanel.master.auth.FakeAccessResolver
import io.craftpanel.master.auth.Permission
import io.craftpanel.master.auth.ScopeType
import io.craftpanel.master.service.repo.PushSubscriptionRepository
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import kotlin.uuid.Uuid

class AlertAudienceResolverTest :
    FunSpec({

        fun subscriptionRepository(rows: MutableList<PushSubscriptionRow>): PushSubscriptionRepository = object : PushSubscriptionRepository {
            override fun upsert(userId: Uuid, endpoint: String, p256dh: String, auth: String, userAgent: String?): PushSubscriptionRow {
                val row = PushSubscriptionRow(
                    id = Uuid.random(),
                    userId = userId,
                    endpoint = endpoint,
                    p256dh = p256dh,
                    auth = auth,
                    userAgent = userAgent,
                    failureCount = 0,
                    createdAt = "2026-01-01T00:00:00Z",
                    lastSeenAt = "2026-01-01T00:00:00Z"
                )
                rows += row
                return row
            }

            override fun deleteByEndpoint(userId: Uuid, endpoint: String): Boolean = rows.removeIf { it.userId == userId && it.endpoint == endpoint }
            override fun deleteByEndpoint(endpoint: String) {
                rows.removeIf { it.endpoint == endpoint }
            }
            override fun listByUser(userId: Uuid): List<PushSubscriptionRow> = rows.filter { it.userId == userId }
            override fun listAll(): List<PushSubscriptionRow> = rows.toList()
            override fun recordSuccess(endpoint: String) = Unit
            override fun recordFailure(endpoint: String) = Unit
            override fun deleteAll() = rows.clear()
        }

        fun notification(scope: ScopeType, scopeId: Uuid = Uuid.random(), networkId: Uuid? = null) = AlertNotification(
            eventId = "e1",
            thresholdId = "t1",
            scope = scope,
            scopeId = scopeId,
            scopeLabel = scope.name,
            targetName = "target",
            networkId = networkId,
            networkName = null,
            metric = "cpu_percent",
            message = "high cpu",
            firedAt = "2026-01-01T00:00:00Z",
            resolvedAt = null,
            urlPath = "/alerts"
        )

        fun subscribe(repository: PushSubscriptionRepository, userId: Uuid): PushSubscriptionRow = repository.upsert(userId, "https://push.example.com/$userId", "p256dh", "auth", null)

        test("server alerts reach global and in-network server.alerts holders, not plain viewers") {
            val rows = mutableListOf<PushSubscriptionRow>()
            val repository = subscriptionRepository(rows)
            val access = FakeAccessResolver()
            val serverId = access.addServer(Uuid.random())
            val networkId = access.addNetwork()
            val inNetworkServer = access.addServer(Uuid.random(), networkId)
            val globalAdmin = Uuid.random()
            val networkAdmin = Uuid.random()
            val viewer = Uuid.random()
            access.grant(globalAdmin, Permission.SERVER_ALERTS)
            access.grant(networkAdmin, Permission.SERVER_ALERTS, ScopeType.NETWORK, networkId)
            access.grant(viewer, Permission.SERVER_VIEW)
            listOf(globalAdmin, networkAdmin, viewer).forEach { subscribe(repository, it) }

            val resolver = AlertAudienceResolver(repository, access)
            resolver.resolve(notification(ScopeType.SERVER, serverId)).map { it.userId } shouldContainExactlyInAnyOrder listOf(globalAdmin)
            resolver.resolve(notification(ScopeType.SERVER, inNetworkServer, networkId)).map { it.userId } shouldContainExactlyInAnyOrder listOf(globalAdmin, networkAdmin)
        }

        test("node alerts reach node.alerts holders but not server admins") {
            val rows = mutableListOf<PushSubscriptionRow>()
            val repository = subscriptionRepository(rows)
            val access = FakeAccessResolver()
            val serverAdmin = Uuid.random()
            val nodeAdmin = Uuid.random()
            access.grant(serverAdmin, Permission.SERVER_ALERTS)
            access.grant(nodeAdmin, Permission.NODE_ALERTS)
            subscribe(repository, serverAdmin)
            subscribe(repository, nodeAdmin)

            val resolver = AlertAudienceResolver(repository, access)
            resolver.resolve(notification(ScopeType.NODE)).map { it.userId } shouldContainExactlyInAnyOrder listOf(nodeAdmin)
        }

        test("a user without a matching permission receives nothing") {
            val rows = mutableListOf<PushSubscriptionRow>()
            val repository = subscriptionRepository(rows)
            val access = FakeAccessResolver()
            val viewer = Uuid.random()
            access.grant(viewer, Permission.SERVER_VIEW)
            subscribe(repository, viewer)

            val resolver = AlertAudienceResolver(repository, access)
            resolver.resolve(notification(ScopeType.SERVER)).size shouldBe 0
            resolver.resolve(notification(ScopeType.NODE)).size shouldBe 0
        }
    })
