package craftpanel.systemtest.auth

import craftpanel.systemtest.client.api.DefaultApi
import craftpanel.systemtest.client.model.*
import craftpanel.systemtest.harness.AuthHelper
import craftpanel.systemtest.harness.BaseSystemTest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.annotation.Tags
import io.kotest.matchers.collections.*
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.openapitools.client.infrastructure.ApiClient
import org.openapitools.client.infrastructure.ClientException

@Tags("Auth")
class PermissionsTest : BaseSystemTest() {

    private lateinit var serverId: String

    init {
        beforeSpec {
            serverId = helper.createTestServer(nodeId)
        }

        afterSpec {
            runCatching { api.deleteServer(serverId) }
        }

        context("Multi-user permission enforcement") {

            should("reject listing servers for a user without any assignment") {
                val email = "perm-no-list-${System.currentTimeMillis()}@test.com"
                createViewerUser(email, "password-1234")
                withViewerApi(email, "password-1234") { vApi ->
                    val servers = vApi.listServers()
                    servers.shouldBeEmpty()
                }
                cleanupUser(email)
            }

            should("reject listing users for a user without any assignment") {
                val email = "perm-no-users-${System.currentTimeMillis()}@test.com"
                createViewerUser(email, "password-1234")
                withViewerApi(email, "password-1234") { vApi ->
                    val ex = shouldThrow<ClientException> { vApi.listUsers() }
                    ex.statusCode shouldBe 403
                }
                cleanupUser(email)
            }

            should("reject viewing system settings for a user without any assignment") {
                val email = "perm-no-settings-${System.currentTimeMillis()}@test.com"
                createViewerUser(email, "password-1234")
                withViewerApi(email, "password-1234") { vApi ->
                    val ex = shouldThrow<ClientException> { vApi.getSystemSettings() }
                    ex.statusCode shouldBe 403
                }
                cleanupUser(email)
            }

            should("reject listing nodes for a user without any assignment") {
                val email = "perm-no-nodes-${System.currentTimeMillis()}@test.com"
                createViewerUser(email, "password-1234")
                withViewerApi(email, "password-1234") { vApi ->
                    val ex = shouldThrow<ClientException> { vApi.listNodes() }
                    ex.statusCode shouldBe 403
                }
                cleanupUser(email)
            }

            should("let a GLOBAL viewer list servers and see details") {
                val email = "perm-global-view-${System.currentTimeMillis()}@test.com"
                val (_, groupId) = createViewerUserWithGlobalAssignment(email, "password-1234")
                withViewerApi(email, "password-1234") { vApi ->
                    val servers = vApi.listServers()
                    servers.map { it.id } shouldContain serverId

                    val server = vApi.getServer(serverId)
                    server.id shouldBe serverId

                    val networks = vApi.listNetworks()
                    networks shouldNotBe null
                }
                api.deleteGroup(groupId)
                cleanupUser(email)
            }

            should("reject start/stop/delete for a GLOBAL viewer") {
                val email = "perm-global-cmd-${System.currentTimeMillis()}@test.com"
                val (_, groupId) = createViewerUserWithGlobalAssignment(email, "password-1234")
                withViewerApi(email, "password-1234") { vApi ->
                    shouldThrow<ClientException> { vApi.startServer(serverId) }.statusCode shouldBe 403
                    shouldThrow<ClientException> { vApi.stopServer(serverId) }.statusCode shouldBe 403
                    shouldThrow<ClientException> { vApi.deleteServer(serverId) }.statusCode shouldBe 403
                }
                api.deleteGroup(groupId)
                cleanupUser(email)
            }

            should("reject admin endpoints for a GLOBAL viewer") {
                val email = "perm-global-admin-${System.currentTimeMillis()}@test.com"
                val (_, groupId) = createViewerUserWithGlobalAssignment(email, "password-1234")
                withViewerApi(email, "password-1234") { vApi ->
                    shouldThrow<ClientException> { vApi.listUsers() }
                    shouldThrow<ClientException> { vApi.listGroups() }
                    shouldThrow<ClientException> { vApi.getSystemSettings() }
                    shouldThrow<ClientException> { vApi.listNodes() }
                }
                api.deleteGroup(groupId)
                cleanupUser(email)
            }

            should("show only the assigned server to a SERVER-scoped user") {
                val otherServer = helper.createTestServer(nodeId)
                val email = "perm-scoped-${System.currentTimeMillis()}@test.com"
                val groupId = createScopedViewerUser(email, "password-1234", serverId)
                withViewerApi(email, "password-1234") { vApi ->
                    val servers = vApi.listServers()
                    servers.map { it.id } shouldContain serverId
                    servers.map { it.id } shouldNotContain otherServer
                }
                api.deleteGroup(groupId)
                cleanupUser(email)
                runCatching { api.deleteServer(otherServer) }
            }

            should("let a SERVER-scoped user get the assigned server") {
                val email = "perm-scoped-get-${System.currentTimeMillis()}@test.com"
                val groupId = createScopedViewerUser(email, "password-1234", serverId)
                withViewerApi(email, "password-1234") { vApi ->
                    val server = vApi.getServer(serverId)
                    server.id shouldBe serverId
                }
                api.deleteGroup(groupId)
                cleanupUser(email)
            }

            should("reject login for an inactive user") {
                val email = "perm-inactive-${System.currentTimeMillis()}@test.com"
                val (userId, groupId) = createViewerUserWithGlobalAssignment(email, "password-1234")
                api.updateUser(userId, PatchUserRequest(isActive = false))
                val ex = shouldThrow<ClientException> {
                    AuthHelper(DefaultApi(basePath = masterApiUrl))
                        .login(email = email, password = "password-1234")
                }
                ex.statusCode shouldBe 401
                api.updateUser(userId, PatchUserRequest(isActive = true))
                api.deleteGroup(groupId)
                cleanupUser(email)
            }

            should("show all servers in the network to a NETWORK-scoped user") {
                val net = api.createNetwork(
                    CreateNetworkRequest(name = "perm-net-${System.currentTimeMillis()}")
                )
                val s1 = api.createServer(
                    CreateServerRequest(
                        name = "net-s1-${System.currentTimeMillis()}",
                        nodeId = nodeId,
                        serverType = ServerType.PAPER,
                        mcVersion = "1.21.4",
                        itzgImageTag = "latest",
                        memoryMb = 256,
                        cpuLimitMillicores = 1000,
                        networkId = net.id
                    )
                )
                val s2 = api.createServer(
                    CreateServerRequest(
                        name = "net-s2-${System.currentTimeMillis()}",
                        nodeId = nodeId,
                        serverType = ServerType.PAPER,
                        mcVersion = "1.21.4",
                        itzgImageTag = "latest",
                        memoryMb = 256,
                        cpuLimitMillicores = 1000,
                        networkId = net.id
                    )
                )
                try {
                    val email = "perm-net-scope-${System.currentTimeMillis()}@test.com"
                    val group = api.createGroup(
                        CreateGroupRequest(name = "net-scope-group-${System.currentTimeMillis()}")
                    )
                    api.setGroupPermissions(
                        group.id,
                        PutGroupPermissionsRequest(permissions = listOf("server.view"))
                    )
                    val user = api.createUser(
                        CreateUserRequest(
                            username = "net-scope-${System.currentTimeMillis()}",
                            email = email,
                            password = "password-1234"
                        )
                    )
                    api.createAssignment(
                        user.id,
                        CreateAssignmentRequest(
                            groupId = group.id,
                            scopeType = "NETWORK",
                            scopeId = net.id
                        )
                    )
                    withViewerApi(email, "password-1234") { vApi ->
                        val servers = vApi.listServers()
                        servers.map { it.id } shouldContain s1.id
                        servers.map { it.id } shouldContain s2.id
                    }
                    api.deleteGroup(group.id)
                    cleanupUser(email)
                } finally {
                    runCatching { api.deleteServer(s1.id) }
                    runCatching { api.deleteServer(s2.id) }
                    runCatching { api.deleteNetwork(net.id) }
                }
            }

            should("let a user with start but not stop permission start but not stop") {
                val email = "perm-start-only-${System.currentTimeMillis()}@test.com"
                val group = api.createGroup(
                    CreateGroupRequest(name = "start-only-group-${System.currentTimeMillis()}")
                )
                api.setGroupPermissions(
                    group.id,
                    PutGroupPermissionsRequest(permissions = listOf("server.start", "server.view"))
                )
                val user = api.createUser(
                    CreateUserRequest(
                        username = "start-only-${System.currentTimeMillis()}",
                        email = email,
                        password = "password-1234"
                    )
                )
                api.createAssignment(
                    user.id,
                    CreateAssignmentRequest(
                        groupId = group.id,
                        scopeType = "GLOBAL"
                    )
                )
                try {
                    withViewerApi(email, "password-1234") { vApi ->
                        vApi.startServer(serverId)
                        val ex = shouldThrow<ClientException> { vApi.stopServer(serverId) }
                        ex.statusCode shouldBe 403
                    }
                } finally {
                    api.deleteGroup(group.id)
                    cleanupUser(email)
                }
            }

            should("reject login for a deleted user") {
                val email = "perm-deleted-${System.currentTimeMillis()}@test.com"
                val (userId, groupId) = createViewerUserWithGlobalAssignment(email, "password-1234")
                api.deleteUser(userId)
                val ex = shouldThrow<ClientException> {
                    AuthHelper(DefaultApi(basePath = masterApiUrl))
                        .login(email = email, password = "password-1234")
                }
                ex.statusCode shouldBe 401
                api.deleteGroup(groupId)
                cleanupUser(email)
            }

            should("show an empty server list to a user without server.view") {
                val email = "perm-no-view-${System.currentTimeMillis()}@test.com"
                val group = api.createGroup(
                    CreateGroupRequest(name = "no-view-group-${System.currentTimeMillis()}")
                )
                api.setGroupPermissions(
                    group.id,
                    PutGroupPermissionsRequest(permissions = listOf("system.settings"))
                )
                val user = api.createUser(
                    CreateUserRequest(
                        username = "no-view-${System.currentTimeMillis()}",
                        email = email,
                        password = "password-1234"
                    )
                )
                api.createAssignment(
                    user.id,
                    CreateAssignmentRequest(groupId = group.id, scopeType = "GLOBAL")
                )
                try {
                    withViewerApi(email, "password-1234") { vApi ->
                        val servers = vApi.listServers()
                        servers.shouldBeEmpty()
                    }
                } finally {
                    api.deleteGroup(group.id)
                    cleanupUser(email)
                }
            }

            should("return 403 when listing users without system.users") {
                val email = "perm-no-users-${System.currentTimeMillis()}@test.com"
                val group = api.createGroup(
                    CreateGroupRequest(name = "no-users-group-${System.currentTimeMillis()}")
                )
                api.setGroupPermissions(
                    group.id,
                    PutGroupPermissionsRequest(permissions = listOf("server.view"))
                )
                val user = api.createUser(
                    CreateUserRequest(
                        username = "no-users-${System.currentTimeMillis()}",
                        email = email,
                        password = "password-1234"
                    )
                )
                api.createAssignment(
                    user.id,
                    CreateAssignmentRequest(groupId = group.id, scopeType = "GLOBAL")
                )
                try {
                    withViewerApi(email, "password-1234") { vApi ->
                        val ex = shouldThrow<ClientException> { vApi.listUsers() }
                        ex.statusCode shouldBe 403
                    }
                } finally {
                    api.deleteGroup(group.id)
                    cleanupUser(email)
                }
            }

            should("return 403 when reading system settings without system.settings") {
                val email = "perm-no-settings-${System.currentTimeMillis()}@test.com"
                val group = api.createGroup(
                    CreateGroupRequest(name = "no-settings-group-${System.currentTimeMillis()}")
                )
                api.setGroupPermissions(
                    group.id,
                    PutGroupPermissionsRequest(permissions = listOf("server.view"))
                )
                val user = api.createUser(
                    CreateUserRequest(
                        username = "no-settings-${System.currentTimeMillis()}",
                        email = email,
                        password = "password-1234"
                    )
                )
                api.createAssignment(
                    user.id,
                    CreateAssignmentRequest(groupId = group.id, scopeType = "GLOBAL")
                )
                try {
                    withViewerApi(email, "password-1234") { vApi ->
                        val ex = shouldThrow<ClientException> { vApi.getSystemSettings() }
                        ex.statusCode shouldBe 403
                    }
                } finally {
                    api.deleteGroup(group.id)
                    cleanupUser(email)
                }
            }

            should("return 403 when listing groups without system.groups") {
                val email = "perm-no-groups-${System.currentTimeMillis()}@test.com"
                val group = api.createGroup(
                    CreateGroupRequest(name = "no-groups-group-${System.currentTimeMillis()}")
                )
                api.setGroupPermissions(
                    group.id,
                    PutGroupPermissionsRequest(permissions = listOf("server.view"))
                )
                val user = api.createUser(
                    CreateUserRequest(
                        username = "no-groups-${System.currentTimeMillis()}",
                        email = email,
                        password = "password-1234"
                    )
                )
                api.createAssignment(
                    user.id,
                    CreateAssignmentRequest(groupId = group.id, scopeType = "GLOBAL")
                )
                try {
                    withViewerApi(email, "password-1234") { vApi ->
                        val ex = shouldThrow<ClientException> { vApi.listGroups() }
                        ex.statusCode shouldBe 403
                    }
                } finally {
                    api.deleteGroup(group.id)
                    cleanupUser(email)
                }
            }

            should("return 403 when listing alert thresholds without alert permissions") {
                val email = "perm-no-alerts-${System.currentTimeMillis()}@test.com"
                val group = api.createGroup(
                    CreateGroupRequest(name = "no-alerts-group-${System.currentTimeMillis()}")
                )
                api.setGroupPermissions(
                    group.id,
                    PutGroupPermissionsRequest(permissions = listOf("server.view"))
                )
                val user = api.createUser(
                    CreateUserRequest(
                        username = "no-alerts-${System.currentTimeMillis()}",
                        email = email,
                        password = "password-1234"
                    )
                )
                api.createAssignment(
                    user.id,
                    CreateAssignmentRequest(groupId = group.id, scopeType = "GLOBAL")
                )
                try {
                    withViewerApi(email, "password-1234") { vApi ->
                        val ex = shouldThrow<ClientException> { vApi.listAlertThresholds() }
                        ex.statusCode shouldBe 403
                    }
                } finally {
                    api.deleteGroup(group.id)
                    cleanupUser(email)
                }
            }
        }
    }

    private suspend fun createViewerUser(email: String, password: String) {
        val group = api.createGroup(
            CreateGroupRequest(name = "viewer-group-${System.currentTimeMillis()}")
        )
        api.setGroupPermissions(
            group.id,
            PutGroupPermissionsRequest(permissions = listOf("server.view"))
        )
        api.createUser(
            CreateUserRequest(
                username = "viewer-${System.currentTimeMillis()}",
                email = email,
                password = password
            )
        )
    }

    private suspend fun createViewerUserWithGlobalAssignment(email: String, password: String): Pair<String, String> {
        val group = api.createGroup(
            CreateGroupRequest(name = "viewer-group-${System.currentTimeMillis()}")
        )
        api.setGroupPermissions(
            group.id,
            PutGroupPermissionsRequest(permissions = listOf("server.view"))
        )
        val user = api.createUser(
            CreateUserRequest(
                username = "viewer-${System.currentTimeMillis()}",
                email = email,
                password = password
            )
        )
        api.createAssignment(
            user.id,
            CreateAssignmentRequest(
                groupId = group.id,
                scopeType = "GLOBAL"
            )
        )
        return user.id to group.id
    }

    private suspend fun createScopedViewerUser(email: String, password: String, scopedServerId: String): String {
        val group = api.createGroup(
            CreateGroupRequest(name = "scoped-group-${System.currentTimeMillis()}")
        )
        api.setGroupPermissions(
            group.id,
            PutGroupPermissionsRequest(permissions = listOf("server.view"))
        )
        val user = api.createUser(
            CreateUserRequest(
                username = "scoped-${System.currentTimeMillis()}",
                email = email,
                password = password
            )
        )
        api.createAssignment(
            user.id,
            CreateAssignmentRequest(
                groupId = group.id,
                scopeType = "SERVER",
                scopeId = scopedServerId
            )
        )
        return group.id
    }

    private suspend fun cleanupUser(email: String) {
        try {
            val user = api.listUsers().users.first { it.email == email }
            runCatching { api.deleteUser(user.id) }
        } catch (_: Exception) {
        }
    }

    private suspend fun <T> withViewerApi(email: String, password: String, block: suspend (DefaultApi) -> T): T {
        val savedToken = ApiClient.accessToken
        try {
            val viewerApi = DefaultApi(basePath = masterApiUrl)
            AuthHelper(viewerApi).login(email = email, password = password)
            return block(viewerApi)
        } finally {
            ApiClient.accessToken = savedToken
        }
    }
}
