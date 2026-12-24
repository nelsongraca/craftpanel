package io.craftpanel.master

import io.craftpanel.common.ContainerNames
import io.craftpanel.master.config.ImagesConfig
import io.craftpanel.master.service.AgentGateway
import io.craftpanel.master.service.ContainerLifecycle
import io.craftpanel.master.service.ModService
import io.craftpanel.master.service.ServerHostnames
import io.craftpanel.master.service.ServerIntent
import io.craftpanel.master.service.ServerSpecSync
import io.craftpanel.master.service.SettingsProvider
import io.craftpanel.master.service.repo.impl.SettingsRepositoryImpl
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A fully-wired [ServerSpecSync] backed by the test repos, so `reconcile` builds the real runtime
 * spec and detects spec changes in tests that exercise pending-restart and delivery behaviour.
 */
fun testServerSpecSync(
    repos: TestRepositories,
    gateway: AgentGateway = TestAgentGateway(),
    imagesProvider: () -> ImagesConfig = { ImagesConfig("itzg/minecraft-server", "itzg/mc-proxy") },
    containerNamePrefix: String = ContainerNames.DEFAULT_PREFIX,
    restartBudgetProvider: () -> Pair<Int, Long> = { 5 to 600L },
    jvmMetricsPollIntervalProvider: () -> Int = { 30 }
): ServerSpecSync = ServerSpecSync(
    gateway = gateway,
    modService = ModService(modRepository = repos.modRepository, serverRepository = repos.serverRepository),
    serverRepository = repos.serverRepository,
    envVarsRepository = repos.envVarsRepository,
    extraPortRepository = repos.extraPortRepository,
    serverHostnames = ServerHostnames(SettingsProvider(SettingsRepositoryImpl()), repos.serverRepository),
    imagesProvider = imagesProvider,
    containerNamePrefix = containerNamePrefix,
    restartBudgetProvider = restartBudgetProvider,
    jvmMetricsPollIntervalProvider = jvmMetricsPollIntervalProvider
)

/** A lifecycle wired to a matching [ServerSpecSync], for tests that exercise start/stop/remove. */
fun testContainerLifecycle(
    repos: TestRepositories,
    gateway: AgentGateway = TestAgentGateway(),
    specSync: ServerSpecSync = testServerSpecSync(repos, gateway),
    containerNamePrefix: String = ContainerNames.DEFAULT_PREFIX,
    startTimeout: Duration = 30.seconds,
    stopTimeout: Duration = 45.seconds,
    removeTimeout: Duration = 10.seconds
): ContainerLifecycle = ContainerLifecycle(
    gateway = gateway,
    serverIntent = ServerIntent(repos.serverRepository),
    specSync = specSync,
    containerNamePrefix = containerNamePrefix,
    stopTimeout = stopTimeout,
    startTimeout = startTimeout,
    removeTimeout = removeTimeout
)
