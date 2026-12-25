package io.craftpanel.master.auth

import io.craftpanel.master.notifications.NotificationChannelScope
import io.craftpanel.master.notifications.NotificationChannelScopeType
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.uuid.Uuid

class AccessPolicyTest :
    FunSpec({

        test("alertAccess derives global server alerts and node alerts from visible targets") {
            val access = FakeAccessResolver()
            val userId = Uuid.random()
            val networkId = access.addNetwork()
            val inNetwork = access.addServer(Uuid.random(), networkId)
            val unrelated = access.addServer(Uuid.random())
            access.grant(userId, Permission.SERVER_ALERTS, ScopeType.NETWORK, networkId)
            access.grant(userId, Permission.NODE_ALERTS)

            val alert = access.alertAccess(userId)

            alert.globalServerAlerts shouldBe false
            alert.serverIds shouldBe setOf(inNetwork)
            alert.nodeAlerts shouldBe true
            alert.any() shouldBe true
            alert.canManageServer(inNetwork) shouldBe true
            alert.canManageServer(unrelated) shouldBe false
            alert.canRead(ScopeType.SERVER.name, inNetwork) shouldBe true
            alert.canRead(ScopeType.NODE.name, Uuid.random()) shouldBe true
        }

        test("alertAccess global grant permits every server and requires node.alerts for nodes") {
            val access = FakeAccessResolver()
            val userId = Uuid.random()
            access.grant(userId, Permission.SERVER_ALERTS)

            val alert = access.alertAccess(userId)

            alert.globalServerAlerts shouldBe true
            alert.serverIds shouldBe emptySet()
            alert.nodeAlerts shouldBe false
            alert.canManageServer(Uuid.random()) shouldBe true
            alert.canRead(ScopeType.NODE.name, Uuid.random()) shouldBe false
        }

        test("channelAccess expands server and network scopes from the same targets") {
            val access = FakeAccessResolver()
            val userId = Uuid.random()
            val networkId = access.addNetwork()
            val otherNetwork = access.addNetwork()
            val inNetwork = access.addServer(Uuid.random(), networkId)
            val unrelated = access.addServer(Uuid.random())
            access.grant(userId, Permission.SERVER_NOTIFICATIONS, ScopeType.NETWORK, networkId)
            access.grant(userId, Permission.NODE_NOTIFICATIONS)

            val channel = access.channelAccess(userId)

            channel.allServers shouldBe false
            channel.networkIds shouldBe setOf(networkId)
            channel.serverIds shouldBe setOf(inNetwork)
            channel.nodeNotifications shouldBe true
            channel.canUseScope(NotificationChannelScopeType.NETWORK, networkId) shouldBe true
            channel.canUseScope(NotificationChannelScopeType.NETWORK, otherNetwork) shouldBe false
            channel.canUseScope(NotificationChannelScopeType.SERVER, inNetwork) shouldBe true
            channel.canUseScope(NotificationChannelScopeType.SERVER, unrelated) shouldBe false
            channel.canUseScope(NotificationChannelScopeType.ALL_SERVERS, null) shouldBe false
            channel.canUseScope(NotificationChannelScopeType.ALL_NODES, null) shouldBe true
            channel.canUseScope(NotificationChannelScopeType.NODE, Uuid.random()) shouldBe true
            channel.canManage(
                listOf(
                    NotificationChannelScope(NotificationChannelScopeType.NETWORK, networkId),
                    NotificationChannelScope(NotificationChannelScopeType.SERVER, inNetwork)
                )
            ) shouldBe true
            channel.canManage(
                listOf(NotificationChannelScope(NotificationChannelScopeType.SERVER, unrelated))
            ) shouldBe false
        }

        test("channelAccess global server grant permits all-server scopes but not nodes without node.notifications") {
            val access = FakeAccessResolver()
            val userId = Uuid.random()
            access.grant(userId, Permission.SERVER_NOTIFICATIONS)

            val channel = access.channelAccess(userId)

            channel.allServers shouldBe true
            channel.nodeNotifications shouldBe false
            channel.canUseScope(NotificationChannelScopeType.ALL_SERVERS, null) shouldBe true
            channel.canUseScope(NotificationChannelScopeType.NETWORK, Uuid.random()) shouldBe true
            channel.canUseScope(NotificationChannelScopeType.SERVER, Uuid.random()) shouldBe true
            channel.canUseScope(NotificationChannelScopeType.ALL_NODES, null) shouldBe false
            channel.canUseScope(NotificationChannelScopeType.NODE, Uuid.random()) shouldBe false
            channel.canManage(emptyList()) shouldBe false
        }
    })
