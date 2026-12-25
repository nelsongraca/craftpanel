package io.craftpanel.master

import io.craftpanel.master.auth.AccessResolver
import io.craftpanel.master.auth.SessionGuard
import io.craftpanel.master.auth.installAccessResolver
import io.craftpanel.master.auth.routes.authRoutes
import io.craftpanel.master.config.AppConfig
import io.craftpanel.master.routes.*
import io.craftpanel.master.service.ServerExposureService
import io.ktor.server.routing.*
import org.koin.ktor.ext.get

fun Route.registerAppRoutes() {
    val cfg = get<AppConfig>()
    application.installAccessResolver(get<AccessResolver>(), get<SessionGuard>())
    brandingRoutes(get(), get())
    authRoutes(get(), get(), get(), get(), get(), get(), get(), cfg.auth.secureCookies, cfg.auth.cookieDomain)
    nodeIpRoutes()
    nodesRoutes(get())
    networksRoutes(get(), get())
    serversRoutes(get(), get(), get(), get(), get<ServerExposureService>(), get(), get(), get())
    serverExtraPortsRoutes(get(), get(), get())
    usersRoutes(get())
    groupsRoutes(get())
    assignmentsRoutes(get())
    systemRoutes(get(), get())
    consoleRoutes(get(), get(), get())
    filesRoutes(get(), cfg.upload.maxFilesPerBatch)
    backupsRoutes(get())
    scheduledJobsRoutes(get())
    configRoutes(get(), get(), get())
    modsRoutes(get(), get(), get())
    dashboardWsRoutes(get(), get())
    alertsRoutes(get())
    pushNotificationRoutes(get(), get())
    notificationChannelRoutes(get())
    migrationsRoutes(get(), get())
}
