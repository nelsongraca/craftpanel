package io.craftpanel.master.di

import io.craftpanel.master.auth.*
import io.craftpanel.master.config.AppConfig
import io.craftpanel.master.crypto.SecretCipher
import io.craftpanel.master.dns.DnsProviderResolver
import io.craftpanel.master.docker.MasterDockerClient
import io.craftpanel.master.domain.AgentEvent
import io.craftpanel.master.grpc.*
import io.craftpanel.master.grpc.handlers.*
import io.craftpanel.master.notifications.*
import io.craftpanel.master.notifications.providers.ChannelProviders
import io.craftpanel.master.scheduler.BackupJobHandler
import io.craftpanel.master.scheduler.RconCommandJobHandler
import io.craftpanel.master.scheduler.RetentionJanitor
import io.craftpanel.master.scheduler.ServerRestartJobHandler
import io.craftpanel.master.scheduler.ServerScheduler
import io.craftpanel.master.scheduler.ServerStartJobHandler
import io.craftpanel.master.scheduler.ServerStopJobHandler
import io.craftpanel.master.service.*
import io.craftpanel.master.service.repo.*
import io.craftpanel.master.service.repo.impl.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.serialization.json.Json
import org.koin.core.qualifier.named
import org.koin.dsl.module
import java.util.concurrent.ConcurrentHashMap

val appModule = module {
    // Repositories
    single<NodeRepository> { NodeRepositoryImpl() }
    single<AlertRepository> { AlertRepositoryImpl() }
    single<EnvVarsRepository> { EnvVarsRepositoryImpl() }
    single<ModRepository> { ModRepositoryImpl() }
    single<MigrationRepository> { MigrationRepositoryImpl() }
    single<ServerCloneRepository> { ServerCloneRepositoryImpl() }
    single<PortRepository> { PortRepositoryImpl() }
    single {
        PortAllocator(
            nodeRepository = get(),
            portRepository = get(),
            reservedPorts = { nodeId -> get<TraefikStatusStore>().reservedPorts(nodeId) }
        )
    }
    single<ServerExtraPortRepository> { ServerExtraPortRepositoryImpl(get(), { nodeId -> get<TraefikStatusStore>().reservedPorts(nodeId) }) }
    single<BackupRepository> { BackupRepositoryImpl() }
    single<ProxyBackendRepository> { ProxyBackendRepositoryImpl() }
    single<ContainerMetricsRepository> { ContainerMetricsRepositoryImpl() }
    single<ServerStatusHistoryRepository> { ServerStatusHistoryRepositoryImpl() }
    single<ServerJobRepository> { ServerJobRepositoryImpl() }
    single<ServerRepository> {
        ServerRepositoryImpl()
    }
    single<NetworkRepository> { NetworkRepositoryImpl() }
    single<GroupRepository> { GroupRepositoryImpl() }
    single<UserRepository> { UserRepositoryImpl() }
    single<RecoveryCodeRepository> { RecoveryCodeRepositoryImpl() }
    single<SettingsRepository> { SettingsRepositoryImpl() }
    single { SettingsProvider(get()) }
    // Lazy, restartable DNS provider holder built from DB-backed settings (never from env), so a
    // wrong token cannot make master unbootable.
    single { DnsProviderResolver(settingsProvider = get(), cipher = get()) }
    single { AgentRuntimeSettingsService(settingsProvider = get(), nodeRepository = get(), gateway = get()) }

    // gRPC core
    single { NodeStateReconciler(nodeRepository = get()) }

    // Shared agent events flow
    single { MutableSharedFlow<AgentEvent>(extraBufferCapacity = 1024) }

    // Agent connection registry + outbound gateway
    single { AgentRegistry(get(), get(), get()) }
    single<AgentGateway> { get<AgentRegistry>() }

    // Shared data op context (passed to AgentDataOps and DataOpResponseHandler)
    single { DataOpContext(ConcurrentHashMap(), ConcurrentHashMap()) }

    single { NodeRegistrationService(nodeConfig = get<AppConfig>().node, nodeRepository = get()) }
    single {
        val registry = get<AgentRegistry>()
        AgentDataOps(
            dataOpContext = get(),
            sendToNode = { nodeId, msg -> registry.sendToNode(nodeId, msg) },
            sendToNodeSuspending = { nodeId, msg -> registry.sendToNodeSuspending(nodeId, msg) }
        )
    }

    // Handlers
    single {
        NodeStateHandler(
            agentEvents = get(),
            nodeStateReconciler = get(),
            // Lazy lookup: resolving DesiredStateSyncService here would cycle through
            // ContainerLifecycle → AgentGateway → ControlServiceImpl → this handler.
            pushDesiredStates = { nodeId -> get<DesiredStateSyncService>().pushAllForNode(nodeId) },
            pushRuntimeSettings = { nodeId -> get<AgentRuntimeSettingsService>().pushToNode(nodeId) }
        )
    }
    single { NodeMetricsHandler(get(), get()) }
    single { RouterStatusStore() }
    single { RouterStatusHandler(get()) }
    single { TraefikStatusStore() }
    single { TraefikStatusHandler(get()) }
    single { ContainerMetricsHandler(get()) }
    single { ServerStatusHandler(get()) }
    single { PlayerUpdateHandler(get()) }
    single { ServerDiskUsageHandler(get()) }
    single { BackupHandler(get()) }
    single { MigrationHandler(get()) }
    single { DataOpResponseHandler(get()) }

    single {
        ControlServiceImpl(
            nodeStateReconciler = get(),
            nodeRegistrationService = get(),
            registry = get(),
            dataOpContext = get(),
            nodeStateHandler = get(),
            nodeMetricsHandler = get(),
            containerMetricsHandler = get(),
            serverStatusHandler = get(),
            playerUpdateHandler = get(),
            serverDiskUsageHandler = get(),
            backupHandler = get(),
            migrationHandler = get(),
            dataOpResponseHandler = get(),
            routerStatusHandler = get(),
            traefikStatusHandler = get(),
            agentRuntimeSettingsService = get()
        )
    }
    single { BulkDataServiceImpl(get()) }
    single { DataServiceProxy(get<AgentDataOps>(), get(), get<ServerRepository>(), get<AppConfig>().upload.transferTimeoutMs) }
    single {
        val settingsProvider = get<SettingsProvider>()
        ProxyConfigPatchService(get(), get()) { settingsProvider.images() }
    }

    // Observability — subscribes to agentEvents emitted by AgentRegistry
    single { AlertEvaluator(alertRepository = get()) }
    single(createdAtStart = true) {
        val registry = get<AgentRegistry>()
        NodeObserver(
            agentEvents = registry.agentEvents,
            emitAgentEvent = { event -> registry.emit(event) },
            serverRepository = get(),
            nodeRepository = get(),
            alertEvaluator = get(),
            containerMetricsRepository = get(),
            backupRepository = get()
        ).also { it.start(get(named("appScope"))) }
    }

    // Alert delivery — Web Push + per-network webhook channels
    single(named("notificationJson")) {
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
    single(named("notificationHttpClient")) {
        HttpClient(CIO) {
            expectSuccess = false
            install(HttpTimeout) {
                requestTimeoutMillis = 15_000
                connectTimeoutMillis = 10_000
                socketTimeoutMillis = 15_000
            }
        }
    }
    single<PushSubscriptionRepository> { PushSubscriptionRepositoryImpl() }
    single<NotificationChannelRepository> { NotificationChannelRepositoryImpl() }
    single<AlertThresholdChannelRepository> { AlertThresholdChannelRepositoryImpl() }
    single<VapidKeyRepository> { VapidKeyRepositoryImpl() }
    single { VapidKeyProvider(get<AppConfig>().push, get(), get(), get()) }
    single<PushTransport> { WebPushTransport(get()) }
    single { AlertAudienceResolver(get(), get()) }
    single { WebPushSender(get(), get(), get(), get(), get(named("notificationJson"))) }
    single { AlertContextFactory(get(), get(), get()) }
    single { ChannelProviders() }
    single { NotificationChannelSender(get(), get(named("notificationJson")), get(named("notificationHttpClient")), providers = get()) }
    single { ThresholdChannelRouter(get(), get(), get()) }
    single(createdAtStart = true) {
        NotificationDispatcher(
            agentEvents = get<AgentRegistry>().agentEvents,
            contextFactory = get(),
            webPushSender = get(),
            channelRouter = get()
        ).also { it.start(get(named("appScope"))) }
    }
    single { PushSubscriptionService(get()) }
    single {
        NotificationChannelService(
            channelRepository = get(),
            networkRepository = get(),
            serverRepository = get(),
            nodeRepository = get(),
            cipher = get(),
            router = get(),
            accessResolver = get(),
            channelAccessResolver = get(),
            providers = get()
        )
    }

    // Bounded time-series: prunes status history + metrics past `metric_retention_days`.
    single(createdAtStart = true) {
        RetentionJanitor(
            settingsProvider = get(),
            statusHistoryRepository = get(),
            containerMetricsRepository = get(),
            nodeRepository = get()
        ).also { it.start(get(named("appScope"))) }
    }

    // Auth
    single<AccessResolver> {
        GrantIndexAccessResolver(
            userRepository = get(),
            groupRepository = get(),
            serverRepository = get(),
            networkRepository = get()
        )
    }
    single { NotificationChannelAccessResolver(get()) }
    single { JwtManager(get<AppConfig>().jwt) }
    single { RefreshTokenService(userRepository = get()) }
    single { SessionGuard(userRepository = get()) }
    single { TrustedDeviceService(userRepository = get()) }
    single { WsTicketService() }
    single { WsAuthorization(get(), get()) }
    single { TotpService(cipher = get()) }

    // Domain services
    single {
        UserService(
            userRepository = get(),
            accessResolver = get(),
            refreshTokenService = get(),
            trustedDeviceService = get(),
            wsTicketService = get()
        )
    }
    single { GroupService(groupRepository = get(), accessResolver = get()) }
    single { AssignmentService(userRepository = get(), groupRepository = get(), serverRepository = get(), networkRepository = get(), accessResolver = get()) }
    single {
        SystemService(
            settingsRepository = get(),
            settingsProvider = get(),
            dnsProviderResolver = get(),
            cipher = get(),
            pushRuntimeSettings = { get<AgentRuntimeSettingsService>().pushAll() }
        )
    }
    single { BrandingService(settingsProvider = get()) }
    single { NodeService(gateway = get<AgentGateway>(), nodeRepository = get(), serverRepository = get(), nodeRegistrationService = get(), routerStatusStore = get(), traefikStatusStore = get()) }
    single {
        val endpoint = get<AppConfig>().docker.endpoint
        val dockerClient = if (endpoint.isNotEmpty()) MasterDockerClient.create(endpoint) else null
        NetworkService(
            dockerClient = dockerClient,
            containerNamePrefix = get(named("containerPrefix")),
            networkRepository = get(),
            serverRepository = get(),
            nodeRepository = get(),
            userRepository = get(),
            groupRepository = get()
        )
    }
    single {
        AlertService(
            alertRepository = get(),
            nodeRepository = get(),
            serverRepository = get(),
            channelRepository = get(),
            thresholdChannelRepository = get(),
            accessResolver = get(),
            channelAccessResolver = get()
        )
    }
    single { ModService(modRepository = get(), serverRepository = get()) }
    single { ClientPackService(serverRepository = get(), modRepository = get(), envVarsRepository = get()) }

    single {
        ServerHostnames(
            settingsProvider = get(),
            serverRepository = get()
        )
    }

    single { ServerIntent(serverRepository = get()) }
    single {
        val dataServiceProxy = get<DataServiceProxy>()
        ProxyPatchWriter(patchService = get(), writeFile = dataServiceProxy::writeFile)
    }
    single {
        ContainerLifecycle(
            gateway = get<AgentGateway>(),
            serverIntent = get(),
            specSync = get(),
            containerNamePrefix = get(named("containerPrefix"))
        )
    }
    single {
        val settingsProvider = get<SettingsProvider>()
        val budgetProvider: () -> Pair<Int, Long> = {
            val s = settingsProvider.current()
            s.restartMaxAttempts to s.restartWindowSeconds
        }
        ServerSpecSync(
            gateway = get<AgentGateway>(),
            modService = get(),
            serverRepository = get(),
            envVarsRepository = get(),
            extraPortRepository = get(),
            serverHostnames = get(),
            imagesProvider = { settingsProvider.images() },
            containerNamePrefix = get(named("containerPrefix")),
            restartBudgetProvider = budgetProvider,
            jvmMetricsPollIntervalProvider = { settingsProvider.current().jvmMetricsPollIntervalSeconds }
        )
    }
    single {
        ServerLifecycleService(
            serverRepository = get(),
            serverIntent = get(),
            proxyPatchWriter = get(),
            backendForwardingService = get(),
            specSync = get(),
            cloneDataService = get()
        )
    }
    single {
        ServerExposureService(
            dnsProvider = { get<DnsProviderResolver>().current() },
            specSync = get(),
            serverRepository = get(),
            nodeRepository = get(),
            serverHostnames = get()
        )
    }
    single {
        ServerService(
            gateway = get<AgentGateway>(),
            networkService = get(),
            dnsProvider = { get<DnsProviderResolver>().current() },
            containerNamePrefix = get(named("containerPrefix")),
            serverRepository = get(),
            nodeRepository = get(),
            networkRepository = get(),
            settingsProvider = get(),
            specSync = get(),
            modRepository = get(),
            proxyBackendRepository = get(),
            cloneDataService = get(),
            extraPortRepository = get()
        )
    }
    single {
        ServerProvisioning(
            serverRepository = get(),
            nodeRepository = get(),
            networkRepository = get(),
            settingsProvider = get(),
            portAllocator = get(),
            extraPortRepository = get(),
            envVarsRepository = get(),
            modRepository = get(),
            networkService = get(),
            serverHostnames = get(),
            containerNamePrefix = get(named("containerPrefix"))
        )
    }
    single {
        ServerQueryService(
            serverRepository = get(),
            userRepository = get(),
            groupRepository = get(),
            containerMetricsRepository = get(),
            migrationRepository = get(),
            statusHistoryRepository = get()
        )
    }
    single { BackupService(get<AgentGateway>(), get(), get(), get(), get(named("containerPrefix"))) }
    single { DesiredStateSyncService(serverRepository = get(), serverIntent = get(), specSync = get()) }
    single {
        SecretCipher(
            java.util.Base64.getDecoder()
                .decode(get<AppConfig>().forwarding.key)
        )
    }
    single {
        val dataServiceProxy = get<DataServiceProxy>()
        BackendForwardingService(
            serverRepository = get(),
            proxyBackendRepository = get(),
            envVarsRepository = get(),
            cipher = get(),
            writeFile = dataServiceProxy::writeFile,
            specSync = get()
        )
    }
    single { ProxyBackendService(get(), get(), get(), get(), get()) }
    single { ProxySettingsService(get(), get(), get(), get()) }
    single { EnvVarsService(get(), get(), get()) }
    single { DashboardService(get(), get(), get(), get(), get()) }
    single {
        ExportService(
            serverRepository = get(),
            networkRepository = get(),
            envVarsRepository = get(),
            modRepository = get(),
            extraPortRepository = get(),
            proxyBackendRepository = get(),
            provisioning = get(),
            networkService = get()
        )
    }

    single {
        MigrationService(
            migrationRepository = get<MigrationRepository>(),
            serverRepository = get<ServerRepository>(),
            portAllocator = get(),
            proxyBackendRepository = get<ProxyBackendRepository>(),
            nodeRepository = get<NodeRepository>(),
            gateway = get<AgentGateway>(),
            dnsProvider = { get<DnsProviderResolver>().current() },
            scope = get(named("appScope")),
            lifecycle = get(),
            specSync = get(),
            serverHostnames = get(),
            containerNamePrefix = get(named("containerPrefix"))
        )
    }
    single { BackupJobHandler(get()) }
    single {
        CloneDataService(
            cloneRepository = get(),
            serverRepository = get(),
            nodeRepository = get(),
            envVarsRepository = get(),
            portAllocator = get(),
            gateway = get(),
            scope = get(named("appScope")),
            containerNamePrefix = get(named("containerPrefix"))
        )
    }
    single { ServerStartJobHandler(get()) }
    single { ServerStopJobHandler(get()) }
    single { ServerRestartJobHandler(get()) }
    single { RconCommandJobHandler(get(), get()) }
    single { ScheduledJobService(get(), get()) }
    single {
        ServerScheduler(
            mapOf(
                "BACKUP" to get<BackupJobHandler>(),
                "START" to get<ServerStartJobHandler>(),
                "STOP" to get<ServerStopJobHandler>(),
                "RESTART" to get<ServerRestartJobHandler>(),
                "RCON_COMMAND" to get<RconCommandJobHandler>()
            ),
            get(named("appScope")),
            get(),
            get(),
            get<ServerLifecycleService>()
        )
    }
}
