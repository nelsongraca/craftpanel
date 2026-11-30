package io.craftpanel.master

import io.craftpanel.master.auth.JwtManager
import io.craftpanel.master.config.AppConfig
import io.craftpanel.master.config.JwtConfig
import io.craftpanel.master.di.appModule
import io.craftpanel.master.dns.DnsProviderResolver
import io.craftpanel.master.grpc.GrpcServer
import io.craftpanel.master.routes.*
import io.github.smiley4.ktoropenapi.OpenApi
import io.github.smiley4.ktoropenapi.config.*
import io.github.smiley4.ktoropenapi.openApi
import io.github.smiley4.schemakenerator.swagger.data.RefType
import io.kotest.core.spec.style.FunSpec
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.auth.jwt.*
import io.ktor.server.config.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.ratelimit.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import io.ktor.server.websocket.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.Json
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.koin.ktor.plugin.KoinIsolated
import java.io.File

class OpenApiSpecTask :
    FunSpec({
        test("generate") {
            TestDatabase.initIfNeeded()
            TestDatabase.reset()

            val jwtConfig = JwtConfig(
                secret = "spec-generation-secret-must-be-32-plus-characters!!",
                issuer = "craftpanel",
                audience = "craftpanel",
                expirySeconds = 900
            )
            val stubAppConfig = AppConfig(
                MapApplicationConfig(
                    "app.profile" to "dev",
                    "database.url" to "jdbc:h2:mem:craftpanel_test",
                    "database.username" to "sa",
                    "database.password" to "",
                    "database.maximumPoolSize" to "5",
                    "jwt.secret" to jwtConfig.secret,
                    "jwt.issuer" to jwtConfig.issuer,
                    "jwt.audience" to jwtConfig.audience,
                    "jwt.expirySeconds" to jwtConfig.expirySeconds.toString(),
                    "grpc.port" to "50051",
                    "node.bootstrapToken" to "test",
                    "forwarding.key" to java.util.Base64.getEncoder()
                        .encodeToString(ByteArray(32) { 0x42 })
                )
            )

            testApplication {
                application {
                    install(KoinIsolated) {
                        modules(
                            module {
                                single { stubAppConfig }
                                single(named("appScope")) { this@application as CoroutineScope }
                                single(named("containerPrefix")) { "craftpanel" }
                                single { DnsProviderResolver(get(), get()) }
                                single { GrpcServer(get(), get(), get()) }
                            },
                            appModule
                        )
                    }
                    install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
                    install(WebSockets)
                    install(RateLimit) {
                        register(RateLimitName("auth-login")) { rateLimiter(limit = 100, refillPeriod = kotlin.time.Duration.INFINITE) }
                        register(RateLimitName("auth-refresh")) { rateLimiter(limit = 100, refillPeriod = kotlin.time.Duration.INFINITE) }
                        register(RateLimitName("auth-totp-verify")) { rateLimiter(limit = 100, refillPeriod = kotlin.time.Duration.INFINITE) }
                    }
                    install(OpenApi) {
                        ignoredRouteSelectors += RateLimitRouteSelector::class
                        info {
                            title = "CraftPanel API"
                            version = "1.0.0"
                            description = "CraftPanel master REST API"
                        }
                        server { url = "http://localhost:8080" }
                        security {
                            securityScheme("BearerAuth") {
                                type = AuthType.HTTP
                                scheme = AuthScheme.BEARER
                            }
                            defaultSecuritySchemeNames("BearerAuth")
                        }
                        schemas {
                            generator = SchemaGenerator.kotlinx(json = wsJson) { referencePath = RefType.OPENAPI_SIMPLE }
                            schema<ServerMetricsPayload>("ServerMetricsPayload")
                            schema<ServerStatusPayload>("ServerStatusPayload")
                            schema<ServerPlayersPayload>("ServerPlayersPayload")
                            schema<BackupProgressPayload>("BackupProgressPayload")
                            schema<BackupCompletePayload>("BackupCompletePayload")
                            schema<CloneProgressPayload>("CloneProgressPayload")
                            schema<AlertPayload>("AlertPayload")
                            schema<NodeMetricsPayload>("NodeMetricsPayload")
                            schema<NodeStatusPayload>("NodeStatusPayload")
                            schema<SnapshotPayload>("SnapshotPayload")
                        }
                    }
                    install(Authentication) {
                        jwt("auth-jwt") {
                            realm = "CraftPanel"
                            verifier(JwtManager(jwtConfig).verifier)
                            validate { credential ->
                                if (credential.payload.subject != null) JWTPrincipal(credential.payload) else null
                            }
                            challenge { _, _ ->
                                call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "Unauthorized"))
                            }
                        }
                    }
                    routing {
                        route("openapi.json") { openApi() }
                        registerAppRoutes()
                    }
                }

                val spec = client.get("/openapi.json")
                    .bodyAsText()
                val output = System.getProperty("openapi.output")
                    ?: error("System property 'openapi.output' not set — run via :master:generateOpenApiSpec")
                val outputFile = File(output)
                outputFile.parentFile.mkdirs()
                outputFile.writeText(spec)
            }
        }
    })
