package io.craftpanel.master.routes

import io.craftpanel.master.TestDatabase
import io.craftpanel.master.auth.JwtManager
import io.craftpanel.master.config.JwtConfig
import io.craftpanel.master.crypto.SecretCipher
import io.craftpanel.master.service.BrandingService
import io.craftpanel.master.service.SettingsProvider
import io.craftpanel.master.service.SystemService
import io.craftpanel.master.service.repo.impl.SettingsRepositoryImpl
import io.craftpanel.master.testApp
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Route
import io.ktor.server.testing.testApplication

class BrandingRoutesTest :
    FunSpec({

        val jwtManager = JwtManager(
            JwtConfig(
                secret = "test-secret-that-is-at-least-32-characters!!",
                issuer = "craftpanel-test",
                audience = "craftpanel-test",
                expirySeconds = 900
            )
        )
        val expectedCsp = "default-src 'none'; style-src 'unsafe-inline'; sandbox"
        val cspHeader = "Content-Security-Policy"

        beforeTest {
            TestDatabase.initIfNeeded()
            TestDatabase.reset()
        }

        fun Route.configureBrandingTest() {
            val settingsProvider = SettingsProvider(SettingsRepositoryImpl())
            brandingRoutes(
                SystemService(
                    settingsRepository = SettingsRepositoryImpl(),
                    settingsProvider = settingsProvider,
                    cipher = SecretCipher(ByteArray(32) { 0x42 })
                ),
                BrandingService(settingsProvider = settingsProvider)
            )
        }

        test("logo endpoints send a restrictive CSP header") {
            testApplication {
                testApp { _ -> configureBrandingTest() }

                val logo = client.get("/api/branding/logo")
                logo.status shouldBe HttpStatusCode.OK
                logo.headers[cspHeader] shouldBe expectedCsp

                val svg = client.get("/api/branding/logo.svg")
                svg.status shouldBe HttpStatusCode.OK
                svg.headers[cspHeader] shouldBe expectedCsp
                svg.bodyAsText().startsWith("<svg") shouldBe true
            }
        }
    })
