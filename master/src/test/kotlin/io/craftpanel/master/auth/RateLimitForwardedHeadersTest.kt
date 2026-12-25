package io.craftpanel.master.auth

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.plugins.forwardedheaders.XForwardedHeaders
import io.ktor.server.plugins.origin
import io.ktor.server.plugins.ratelimit.RateLimit
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.time.Duration.Companion.minutes

class RateLimitForwardedHeadersTest :
    FunSpec({
        test("distinct clients have independent buckets and spoofed leading XFF entries are ignored") {
            testApplication {
                application {
                    install(XForwardedHeaders) {
                        skipLastProxies(1)
                    }
                    install(RateLimit) {
                        register(RateLimitName("probe")) {
                            rateLimiter { _, _ ->
                                SettingsRateLimiter(limitProvider = { 1 }, refillPeriod = 1.minutes)
                            }
                            requestKey { call -> call.request.origin.remoteHost }
                        }
                    }
                    routing {
                        rateLimit(RateLimitName("probe")) {
                            get("/probe") { call.respond("ok") }
                        }
                    }
                }

                // Header layout: <spoofed-leading>, <real client>, <trusted proxy>. skipLastProxies(1)
                // ignores the trailing proxy entry and selects the real client.
                val clientA = "198.51.100.1"
                val clientB = "198.51.100.2"
                val proxy = "10.0.0.1"

                val aFirst = client.get("/probe") {
                    header(HttpHeaders.XForwardedFor, "203.0.113.9, $clientA, $proxy")
                }
                aFirst.status shouldBe HttpStatusCode.OK

                // Same client with a different spoofed leading entry shares the exhausted bucket.
                val aSecond = client.get("/probe") {
                    header(HttpHeaders.XForwardedFor, "203.0.113.99, $clientA, $proxy")
                }
                aSecond.status shouldBe HttpStatusCode.TooManyRequests

                // Different client has its own bucket.
                val bFirst = client.get("/probe") {
                    header(HttpHeaders.XForwardedFor, "203.0.113.9, $clientB, $proxy")
                }
                bFirst.status shouldBe HttpStatusCode.OK

                val bSecond = client.get("/probe") {
                    header(HttpHeaders.XForwardedFor, "203.0.113.99, $clientB, $proxy")
                }
                bSecond.status shouldBe HttpStatusCode.TooManyRequests
            }
        }
    })
