package io.craftpanel.master.notifications

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.uuid.Uuid

class NotificationChannelScopeMatcherTest :
    FunSpec({

        val serverId = Uuid.random()
        val otherServerId = Uuid.random()
        val nodeId = Uuid.random()
        val otherNodeId = Uuid.random()
        val networkId = Uuid.random()
        val otherNetworkId = Uuid.random()

        fun scope(type: NotificationChannelScopeType, id: Uuid? = null) = NotificationChannelScope(type, id)

        val serverTarget = ChannelTarget.Server(serverId, networkId)
        val unnetworkedServerTarget = ChannelTarget.Server(serverId, null)
        val nodeTarget = ChannelTarget.Node(nodeId)

        test("ALL_SERVERS covers any server but not nodes") {
            val scopes = listOf(scope(NotificationChannelScopeType.ALL_SERVERS))
            NotificationChannelScopeMatcher.covers(scopes, serverTarget) shouldBe true
            NotificationChannelScopeMatcher.covers(scopes, unnetworkedServerTarget) shouldBe true
            NotificationChannelScopeMatcher.covers(scopes, ChannelTarget.Server(otherServerId, otherNetworkId)) shouldBe true
            NotificationChannelScopeMatcher.covers(scopes, nodeTarget) shouldBe false
        }

        test("NETWORK covers servers in that network only") {
            val scopes = listOf(scope(NotificationChannelScopeType.NETWORK, networkId))
            NotificationChannelScopeMatcher.covers(scopes, serverTarget) shouldBe true
            NotificationChannelScopeMatcher.covers(scopes, ChannelTarget.Server(serverId, otherNetworkId)) shouldBe false
            NotificationChannelScopeMatcher.covers(scopes, unnetworkedServerTarget) shouldBe false
            NotificationChannelScopeMatcher.covers(scopes, nodeTarget) shouldBe false
        }

        test("SERVER covers exactly that server") {
            val scopes = listOf(scope(NotificationChannelScopeType.SERVER, serverId))
            NotificationChannelScopeMatcher.covers(scopes, serverTarget) shouldBe true
            NotificationChannelScopeMatcher.covers(scopes, ChannelTarget.Server(otherServerId, networkId)) shouldBe false
            NotificationChannelScopeMatcher.covers(scopes, nodeTarget) shouldBe false
        }

        test("ALL_NODES covers any node but not servers") {
            val scopes = listOf(scope(NotificationChannelScopeType.ALL_NODES))
            NotificationChannelScopeMatcher.covers(scopes, nodeTarget) shouldBe true
            NotificationChannelScopeMatcher.covers(scopes, ChannelTarget.Node(otherNodeId)) shouldBe true
            NotificationChannelScopeMatcher.covers(scopes, serverTarget) shouldBe false
        }

        test("NODE covers exactly that node") {
            val scopes = listOf(scope(NotificationChannelScopeType.NODE, nodeId))
            NotificationChannelScopeMatcher.covers(scopes, nodeTarget) shouldBe true
            NotificationChannelScopeMatcher.covers(scopes, ChannelTarget.Node(otherNodeId)) shouldBe false
            NotificationChannelScopeMatcher.covers(scopes, serverTarget) shouldBe false
        }

        test("multiple scopes match when any one covers the target") {
            val scopes = listOf(
                scope(NotificationChannelScopeType.SERVER, otherServerId),
                scope(NotificationChannelScopeType.NETWORK, networkId)
            )
            NotificationChannelScopeMatcher.covers(scopes, serverTarget) shouldBe true
            NotificationChannelScopeMatcher.covers(emptyList(), serverTarget) shouldBe false
        }
    })
