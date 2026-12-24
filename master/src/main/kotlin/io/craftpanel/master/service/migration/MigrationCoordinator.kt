package io.craftpanel.master.service.migration

import io.craftpanel.master.database.entity.MigrationStep
import io.craftpanel.master.database.entity.ServerMigration
import io.craftpanel.master.database.schema.*
import io.craftpanel.master.dns.DnsProvider
import io.craftpanel.master.domain.DesiredStatus
import io.craftpanel.master.domain.MigrationStatus
import io.craftpanel.master.domain.MigrationStepStatus
import io.craftpanel.master.domain.ServerStatus
import io.craftpanel.master.service.*
import io.craftpanel.master.service.repo.*
import io.craftpanel.master.service.rsync.RsyncTransferSession
import io.craftpanel.master.service.rsync.RsyncTransferSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.time.Clock
import kotlin.uuid.Uuid

/**
 * Owns collaborators (repositories, gateway, DNS, lifecycle) and behavior for a migration run.
 * State that individual steps read/write lives on [MigrationPlan] instead.
 */
open class MigrationCoordinator(
    val migrationRepository: MigrationRepository,
    val serverRepository: ServerRepository,
    val portAllocator: PortAllocator,
    val proxyBackendRepository: ProxyBackendRepository,
    val nodeRepository: NodeRepository,
    val gateway: AgentGateway,
    val dnsProvider: (() -> DnsProvider?)? = null,
    val lifecycle: ContainerLifecycle,
    val specSync: ServerSpecSync,
    private val serverHostnames: ServerHostnames,
    val scope: CoroutineScope,
    private val eventFlow: MutableSharedFlow<MigrationEvent>?
) {

    private val clock = Clock.System
    private val log = org.slf4j.LoggerFactory.getLogger("MigrationCoordinator")

    private var rsyncSession: RsyncTransferSession? = null

    /** The one rsync session for this migration run, created lazily on first use. */
    open fun rsyncSession(plan: MigrationPlan): RsyncTransferSession = rsyncSession ?: RsyncTransferSession(
        spec = RsyncTransferSpec(
            transferId = plan.migrationIdStr,
            serverId = plan.serverIdStr,
            sourceNodeId = plan.sourceNodeId,
            targetNodeId = plan.targetNodeId,
            targetPrivateIp = plan.targetPrivateIp,
            rsyncImage = plan.rsyncImage,
            containerNamePrefix = plan.containerNamePrefix
        ),
        gateway = gateway,
        portAllocator = portAllocator,
        scope = scope
    ).also { rsyncSession = it }

    /** Closes the migration's rsync session (receiver removal + port release); idempotent. */
    open fun closeRsyncSession() {
        rsyncSession?.close()
        rsyncSession = null
    }

    open suspend fun emit(event: MigrationEvent) {
        eventFlow?.emit(event)
    }

    open fun updateStatus(plan: MigrationPlan, status: MigrationStatus) {
        val ts = clock.now()
        transaction {
            ServerMigration.findById(plan.migrationId)?.let {
                it.status = status.name
                if (status == MigrationStatus.COMPLETED || status == MigrationStatus.FAILED) {
                    it.completedAt = ts.toLocalDateTime(TimeZone.UTC)
                }
            }
        }
        scope.launch { emit(MigrationEvent.Status(status.name)) }
    }

    open fun startStep(plan: MigrationPlan, stepNum: Int, description: String): Uuid {
        val step = transaction {
            MigrationStep.new {
                this.migrationId = EntityID(plan.migrationId, ServerMigrations)
                this.stepNumber = stepNum
                this.description = description
                this.status = MigrationStepStatus.PENDING.name
            }.toMigrationStepRow()
        }
        transaction {
            MigrationStep.findById(step.id)?.let {
                it.status = MigrationStepStatus.RUNNING.name
                it.startedAt = clock.now().toLocalDateTime(TimeZone.UTC)
            }
        }
        scope.launch { emit(MigrationEvent.StepStarted(stepNum, description)) }
        return step.id
    }

    open fun completeStep(stepId: Uuid, success: Boolean, error: String? = null) {
        transaction {
            MigrationStep.findById(stepId)?.let {
                it.status = if (success) MigrationStepStatus.SUCCESS.name else MigrationStepStatus.FAILED.name
                it.completedAt = clock.now().toLocalDateTime(TimeZone.UTC)
                if (error != null) it.errorMessage = error
            }
        }
    }

    open suspend fun failMigration(plan: MigrationPlan, error: String) {
        updateStatus(plan, MigrationStatus.FAILED)
        emit(MigrationEvent.Failed(error))
    }

    open fun restartSource(plan: MigrationPlan) {
        if (plan.sourceStopped) {
            scope.launch {
                runCatching { lifecycle.start(plan.serverRow, nodeId = plan.sourceNodeIdStr) }
            }
        }
        // A clean start/no-restart envelope supersedes the guard.
        plan.sourceGuarded = false
    }

    /**
     * Guards the source from autonomous crash-restart for the duration of the live sync: a crash
     * mid-rsync must not bring the (fingerprinted) source container back and mutate the data set.
     */
    open fun guardSource(plan: MigrationPlan) {
        // A stopped source has no process to crash-restart — and pushing desired=RUNNING would make
        // the agent create/start it, so the guard is only meaningful for a running source.
        if (!ServerStatus.fromDb(plan.serverRow.status).isRunning) {
            plan.sourceGuarded = false
            log.info("Migration ${plan.migrationIdStr}: source ${plan.serverIdStr} is not running — skipping no_restart guard")
            return
        }
        val sent = specSync.sendDesiredState(
            plan.serverRow,
            DesiredStatus.RUNNING,
            nodeId = plan.sourceNodeIdStr,
            noRestart = true
        )
        if (sent) {
            plan.sourceGuarded = true
            log.info("Migration ${plan.migrationIdStr}: source ${plan.serverIdStr} guarded (no_restart) for live sync")
        } else {
            log.warn("Migration ${plan.migrationIdStr}: could not guard source ${plan.serverIdStr} — agent not connected")
        }
    }

    /** Clears the source `no_restart` guard after a failed migration (restarts it if it was stopped). */
    open fun unfreezeSource(plan: MigrationPlan) {
        if (!plan.sourceGuarded) return
        if (plan.sourceStopped) {
            restartSource(plan)
        } else {
            val sent = specSync.sendDesiredState(plan.serverRow, DesiredStatus.RUNNING, nodeId = plan.sourceNodeIdStr)
            if (sent) {
                log.info("Migration ${plan.migrationIdStr}: source ${plan.serverIdStr} no_restart guard cleared")
            } else {
                log.warn("Migration ${plan.migrationIdStr}: could not clear source guard — agent not connected")
            }
        }
        plan.sourceGuarded = false
    }

    open fun updateProxyBackendsAfterMigration(serverId: Uuid, targetIp: String, port: Int) {
        val proxyServerIds = proxyBackendRepository.findProxyServersForBackend(serverId)
        if (proxyServerIds.isEmpty()) return
        for (proxyServerId in proxyServerIds) {
            val proxyServer = serverRepository.findById(proxyServerId) ?: continue
            val sent = specSync.sendDesiredState(proxyServer, DesiredStatus.RUNNING, forceRestart = true)
            if (sent) {
                log.info("Triggered proxy restart for server $proxyServerId after migration of $serverId to $targetIp:$port")
            } else {
                log.warn("Could not reach node ${proxyServer.nodeId} to restart proxy $proxyServerId after migration of $serverId — manual restart may be required")
            }
        }
    }

    open fun resolveTargetDns(plan: MigrationPlan): ServerHostnames.NetworkDns? = serverHostnames.resolveGlobalDns()
}
