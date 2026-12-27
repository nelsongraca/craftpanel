package io.craftpanel.master

import io.craftpanel.master.service.PortAllocator
import io.craftpanel.master.service.repo.*
import io.craftpanel.master.service.repo.impl.*

class TestRepositories {

    val envVarsRepository = EnvVarsRepositoryImpl()
    val modRepository = ModRepositoryImpl()
    val migrationRepository = MigrationRepositoryImpl()
    val portRepository = PortRepositoryImpl()
    val extraPortRepository = ServerExtraPortRepositoryImpl(PortAllocator(NodeRepositoryImpl(), portRepository), { setOf(19132) })
    val backupRepository = BackupRepositoryImpl()
    val proxyBackendRepository = ProxyBackendRepositoryImpl()
    val containerMetricsRepository = ContainerMetricsRepositoryImpl()
    val statusHistoryRepository = ServerStatusHistoryRepositoryImpl()
    val serverJobRepository = ServerJobRepositoryImpl()
    val serverRepository = ServerRepositoryImpl()
    val cloneRepository = ServerCloneRepositoryImpl()
}
