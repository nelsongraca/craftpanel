package io.craftpanel.master.auth

import io.craftpanel.master.service.repo.FakeGroupRepository
import io.craftpanel.master.service.repo.FakeNetworkRepository
import io.craftpanel.master.service.repo.FakeRepositories
import io.craftpanel.master.service.repo.FakeServerRepository
import io.craftpanel.master.service.repo.FakeUserRepository
import io.craftpanel.master.service.repo.NetworkRepository
import io.craftpanel.master.service.repo.NetworkRow
import io.craftpanel.master.service.repo.ServerRepository
import io.craftpanel.master.service.repo.ServerView
import io.craftpanel.master.service.repo.fakeServerView
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import kotlin.uuid.Uuid

class GrantIndexAccessResolverTest :
    FunSpec({

        fun fixture(): Fixture {
            val users = FakeUserRepository()
            val groups = FakeGroupRepository()
            val servers = FakeRepositories()
            val networks = FakeNetworkRepository()
            var now = 1_000L
            val resolver = GrantIndexAccessResolver(
                userRepository = users,
                groupRepository = groups,
                serverRepository = servers.serverRepository,
                networkRepository = networks,
                cacheTtlNanos = 1_000L,
                nowNanos = { now }
            )
            return Fixture(users, groups, servers, networks, resolver, advance = { now += it })
        }

        test("inactive or missing user resolves to empty permissions and no grants") {
            val f = fixture()
            val user = f.users.addUser("inactive", "inactive@example.com", isActive = false)

            f.resolver.permissionsFor(user.id) shouldBe emptySet()
            f.resolver.hasPermission(user.id, Permission.SERVER_VIEW) shouldBe false
            f.resolver.scopesGranting(user.id, Permission.SERVER_VIEW).isEmpty shouldBe true
            f.resolver.visibleTargets(user.id, Permission.SERVER_ALERTS, Permission.NODE_ALERTS) shouldBe
                VisibleTargets(false, emptySet(), emptySet(), false)
            f.resolver.permissionsFor(Uuid.random()) shouldBe emptySet()
        }

        test("global, server, network, and wildcard grants resolve through permissionsFor and scopesGranting") {
            val f = fixture()
            val serverA = f.addServer(networkId = null)
            val network = f.addNetwork()
            val user = f.users.addUser("u", "u@example.com")

            val global = f.groups.addGroup("global", permissions = listOf(Permission.SERVER_VIEW.node))
            val serverGroup = f.groups.addGroup("server", permissions = listOf(Permission.SERVER_ALERTS.node))
            val networkGroup = f.groups.addGroup("network", permissions = listOf("server.*"))
            f.users.addAssignment(user.id, global.id, ScopeType.GLOBAL.name, null)
            f.users.addAssignment(user.id, serverGroup.id, ScopeType.SERVER.name, serverA)
            f.users.addAssignment(user.id, networkGroup.id, ScopeType.NETWORK.name, network)

            f.resolver.permissionsFor(user.id) shouldContainExactlyInAnyOrder listOf(Permission.SERVER_VIEW.node)
            f.resolver.hasPermission(user.id, Permission.SERVER_VIEW) shouldBe true
            f.resolver.hasPermission(user.id, Permission.SERVER_VIEW, serverId = serverA) shouldBe true
            f.resolver.hasPermission(user.id, Permission.SERVER_VIEW, networkId = network) shouldBe true

            val serverScopes = f.resolver.scopesGranting(user.id, Permission.SERVER_ALERTS)
            serverScopes.global shouldBe false
            serverScopes.serverIds shouldBe setOf(serverA)
            serverScopes.networkIds shouldBe setOf(network)

            val wildcardScopes = f.resolver.scopesGranting(user.id, Permission.SERVER_START)
            wildcardScopes.global shouldBe false
            wildcardScopes.networkIds shouldBe setOf(network)

            val otherUser = f.users.addUser("wild", "wild@example.com")
            val wildcardGroup = f.groups.addGroup("wild", permissions = listOf("server.*"))
            f.users.addAssignment(otherUser.id, wildcardGroup.id, ScopeType.NETWORK.name, network)
            f.resolver.hasPermission(otherUser.id, Permission.SERVER_START, networkId = network) shouldBe true
        }

        test("visibleTargets skips the server query for global grants and expands network scopes") {
            val f = fixture()
            val networkA = f.addNetwork()
            val networkB = f.addNetwork()
            val serverInA = f.addServer(networkA)
            val serverInB = f.addServer(networkB)
            val serverScoped = f.addServer(null)
            val user = f.users.addUser("u", "u@example.com")
            val networkGroup = f.groups.addGroup("net", permissions = listOf(Permission.SERVER_ALERTS.node))
            val serverGroup = f.groups.addGroup("srv", permissions = listOf(Permission.SERVER_ALERTS.node))
            val nodeGroup = f.groups.addGroup("node", permissions = listOf(Permission.NODE_ALERTS.node))
            f.users.addAssignment(user.id, networkGroup.id, ScopeType.NETWORK.name, networkA)
            f.users.addAssignment(user.id, serverGroup.id, ScopeType.SERVER.name, serverScoped)
            f.users.addAssignment(user.id, nodeGroup.id, ScopeType.GLOBAL.name, null)

            val scoped = f.resolver.visibleTargets(user.id, Permission.SERVER_ALERTS, Permission.NODE_ALERTS)
            scoped shouldBe VisibleTargets(
                allServers = false,
                serverIds = setOf(serverInA, serverScoped),
                networkIds = setOf(networkA),
                allNodes = true
            )
            (serverInB in scoped.serverIds) shouldBe false

            val admin = f.users.addUser("admin", "admin@example.com")
            val adminGroup = f.groups.addGroup("admin", permissions = listOf(Permission.SERVER_ALERTS.node))
            f.users.addAssignment(admin.id, adminGroup.id, ScopeType.GLOBAL.name, null)
            f.resolver.visibleTargets(admin.id, Permission.SERVER_ALERTS, Permission.NODE_ALERTS) shouldBe
                VisibleTargets(allServers = true, serverIds = emptySet(), networkIds = emptySet(), allNodes = false)
        }

        test("server and network permission maps contain only granted scopes") {
            val f = fixture()
            val networkA = f.addNetwork()
            val networkB = f.addNetwork()
            val serverA = f.addServer(networkA)
            val serverB = f.addServer(null)
            val serverC = f.addServer(networkB)
            val user = f.users.addUser("u", "u@example.com")
            val group = f.groups.addGroup("group", permissions = listOf(Permission.SERVER_VIEW.node, Permission.NETWORK_VIEW.node))
            f.users.addAssignment(user.id, group.id, ScopeType.NETWORK.name, networkA)
            f.users.addAssignment(user.id, group.id, ScopeType.SERVER.name, serverB)

            f.resolver.serverPermissions(user.id).keys shouldBe setOf(serverA, serverB)
            f.resolver.serverPermissions(user.id)[serverA] shouldContainExactlyInAnyOrder listOf(Permission.SERVER_VIEW.node, Permission.NETWORK_VIEW.node)
            f.resolver.networkPermissions(user.id).keys shouldBe setOf(networkA)
            f.resolver.networkPermissions(user.id)[networkA] shouldContainExactlyInAnyOrder listOf(Permission.SERVER_VIEW.node, Permission.NETWORK_VIEW.node)
            (serverC in f.resolver.serverPermissions(user.id)) shouldBe false
        }

        test("scoped targets avoid all-row scans and global visibleTargets skips server queries") {
            val users = FakeUserRepository()
            val groups = FakeGroupRepository()
            val servers = FakeRepositories()
            val networkRepository = FakeNetworkRepository()
            val network = networkRepository.addNetwork("net", null, null)
            val server = Uuid.random()
            servers.servers[server] = fakeServerView(id = server, networkId = network.id)
            val countingServers = CountingServerRepository(FakeServerRepository(servers))
            val countingNetworks = CountingNetworkRepository(networkRepository)
            val resolver = GrantIndexAccessResolver(users, groups, countingServers, countingNetworks)

            val user = users.addUser("u", "u@example.com")
            val group = groups.addGroup("g", permissions = listOf(Permission.SERVER_VIEW.node, Permission.NETWORK_VIEW.node))
            users.addAssignment(user.id, group.id, ScopeType.NETWORK.name, network.id)

            val targets = resolver.visibleTargets(user.id, Permission.SERVER_VIEW, Permission.NODE_ALERTS)
            targets.serverIds shouldBe setOf(server)
            countingServers.listByVisibilityCalls shouldBe 1
            countingServers.listAllCalls shouldBe 0

            resolver.serverPermissions(user.id).keys shouldBe setOf(server)
            countingServers.listAllCalls shouldBe 0
            resolver.networkPermissions(user.id).keys shouldBe setOf(network.id)
            countingNetworks.listByIdsCalls shouldBe 1
            countingNetworks.listAllCalls shouldBe 0

            val admin = users.addUser("admin", "admin@example.com")
            val adminGroup = groups.addGroup("admin", permissions = listOf(Permission.SERVER_VIEW.node))
            users.addAssignment(admin.id, adminGroup.id, ScopeType.GLOBAL.name, null)
            val beforeVisibility = countingServers.listByVisibilityCalls
            resolver.visibleTargets(admin.id, Permission.SERVER_VIEW, Permission.NODE_ALERTS) shouldBe
                VisibleTargets(allServers = true, serverIds = emptySet(), networkIds = emptySet(), allNodes = false)
            countingServers.listByVisibilityCalls shouldBe beforeVisibility
            countingServers.listAllCalls shouldBe 0
        }

        test("cached grants expire after the TTL and invalidate({user})/invalidateAll clear them") {
            val f = fixture()
            val user = f.users.addUser("u", "u@example.com")
            val group = f.groups.addGroup("g", permissions = listOf(Permission.SERVER_VIEW.node))
            f.users.addAssignment(user.id, group.id, ScopeType.GLOBAL.name, null)

            f.resolver.hasPermission(user.id, Permission.SERVER_VIEW) shouldBe true
            f.groups.setPermissions(group.id, listOf(Permission.SERVER_STOP.node))
            f.resolver.hasPermission(user.id, Permission.SERVER_VIEW) shouldBe true // cached
            f.advance(1_000L)
            f.resolver.hasPermission(user.id, Permission.SERVER_VIEW) shouldBe false // expired + reloaded

            f.groups.setPermissions(group.id, listOf(Permission.SERVER_VIEW.node))
            f.resolver.hasPermission(user.id, Permission.SERVER_VIEW) shouldBe false // cached again
            f.resolver.invalidate(user.id)
            f.resolver.hasPermission(user.id, Permission.SERVER_VIEW) shouldBe true

            f.groups.setPermissions(group.id, listOf(Permission.SERVER_STOP.node))
            f.resolver.invalidateAll()
            f.resolver.hasPermission(user.id, Permission.SERVER_VIEW) shouldBe false
        }
    })

private data class Fixture(
    val users: FakeUserRepository,
    val groups: FakeGroupRepository,
    val servers: FakeRepositories,
    val networks: FakeNetworkRepository,
    val resolver: GrantIndexAccessResolver,
    val advance: (Long) -> Unit
) {
    fun addNetwork(): Uuid = networks.addNetwork("net-${Uuid.random()}", null, null).id

    fun addServer(networkId: Uuid?): Uuid {
        val id = Uuid.random()
        servers.servers[id] = fakeServerView(id = id, networkId = networkId)
        return id
    }
}

private class CountingServerRepository(private val delegate: ServerRepository) : ServerRepository by delegate {
    var listAllCalls = 0
    var listByVisibilityCalls = 0

    override fun listAll(): List<ServerView> {
        listAllCalls++
        return delegate.listAll()
    }

    override fun listByVisibility(networkIds: List<Uuid>, serverIds: List<Uuid>): List<ServerView> {
        listByVisibilityCalls++
        return delegate.listByVisibility(networkIds, serverIds)
    }
}

private class CountingNetworkRepository(private val delegate: NetworkRepository) : NetworkRepository by delegate {
    var listAllCalls = 0
    var listByIdsCalls = 0

    override fun listAll(): List<NetworkRow> {
        listAllCalls++
        return delegate.listAll()
    }

    override fun listByIds(ids: List<Uuid>): List<NetworkRow> {
        listByIdsCalls++
        return delegate.listByIds(ids)
    }
}
