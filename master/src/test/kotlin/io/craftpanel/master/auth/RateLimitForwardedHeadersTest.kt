package io.craftpanel.master.auth

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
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
        test("distinct trusted clients have independent buckets and spoofed leading XFF entries are ignored") {
            val resolver = ClientIpResolver(listOf("10.0.0.0/8"))
            testApplication {
                application {
                    install(RateLimit) {
                        register(RateLimitName("probe")) {
                            rateLimiter { _, _ ->
                                SettingsRateLimiter(limitProvider = { 1 }, refillPeriod = 1.minutes)
                            }
                            requestKey { call ->
                                resolver.resolve(
                                    "10.0.0.1",
                                    call.request.headers.getAll(HttpHeaders.XForwardedFor).orEmpty()
                                )
                            }
                        }
                    }
                    routing {
                        rateLimit(RateLimitName("probe")) {
                            get("/probe") { call.respond("ok") }
                        }
                    }
                }

                val clientA = "198.51.100.1"
                val clientB = "198.51.100.2"
                val trustedProxy = "10.0.0.1"

                val aFirst = client.get("/probe") {
                    header(HttpHeaders.XForwardedFor, "203.0.113.9, $clientA, $trustedProxy")
                }
                aFirst.status shouldBe HttpStatusCode.OK

                // Same client with a different spoofed leading entry shares the exhausted bucket.
                val aSecond = client.get("/probe") {
                    header(HttpHeaders.XForwardedFor, "203.0.113.99, $clientA, $trustedProxy")
                }
                aSecond.status shouldBe HttpStatusCode.TooManyRequests

                // Different client has its own bucket.
                val bFirst = client.get("/probe") {
                    header(HttpHeaders.XForwardedFor, "203.0.113.9, $clientB, $trustedProxy")
                }
                bFirst.status shouldBe HttpStatusCode.OK

                val bSecond = client.get("/probe") {
                    header(HttpHeaders.XForwardedFor, "203.0.113.99, $clientB, $trustedProxy")
                }
                bSecond.status shouldBe HttpStatusCode.TooManyRequests
            }
        }

        test("untrusted direct peer ignores spoofed XFF and keys on the peer") {
            val resolver = ClientIpResolver(listOf("10.0.0.0/8"))
            testApplication {
                application {
                    install(RateLimit) {
                        register(RateLimitName("probe")) {
                            rateLimiter { _, _ ->
                                SettingsRateLimiter(limitProvider = { 1 }, refillPeriod = 1.minutes)
                            }
                            requestKey { call ->
                                resolver.resolve(
                                    "198.51.100.50",
                                    call.request.headers.getAll(HttpHeaders.XForwardedFor).orEmpty()
                                )
                            }
                        }
                    }
                    routing {
                        rateLimit(RateLimitName("probe")) {
                            get("/probe") { call.respond("ok") }
                        }
                    }
                }

                client.get("/probe") {
                    header(HttpHeaders.XForwardedFor, "203.0.113.1")
                }.status shouldBe HttpStatusCode.OK

                client.get("/probe") {
                    header(HttpHeaders.XForwardedFor, "203.0.113.2")
                }.status shouldBe HttpStatusCode.TooManyRequests
            }
        }
    })
