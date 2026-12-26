package io.craftpanel.master.config

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.server.config.MapApplicationConfig
import java.util.Base64

class AppConfigTrustedProxyTest :
    FunSpec({
        fun config(trustedProxyCidrs: String? = null): AppConfig {
            val entries = mutableListOf(
                "app.profile" to "dev",
                "database.url" to "jdbc:h2:mem:craftpanel_test",
                "database.username" to "sa",
                "database.password" to "",
                "database.maximumPoolSize" to "5",
                "jwt.secret" to "test-secret-that-is-at-least-32-characters!!",
                "jwt.issuer" to "craftpanel-test",
                "jwt.audience" to "craftpanel-test",
                "jwt.expirySeconds" to "900",
                "grpc.port" to "50051",
                "node.bootstrapToken" to "test-token",
                "forwarding.key" to Base64.getEncoder()
                    .encodeToString(ByteArray(32) { 0x42 })
            )
            if (trustedProxyCidrs != null) {
                entries.add("auth.trustedProxyCidrs" to trustedProxyCidrs)
            }
            return AppConfig(MapApplicationConfig(*entries.toTypedArray()))
        }

        test("trusted proxy CIDRs default to empty and parse comma-separated entries") {
            config().auth.trustedProxyCidrs shouldBe emptyList()
            config("10.0.0.0/8, 172.16.0.0/12,2001:db8::/32").auth.trustedProxyCidrs shouldBe listOf(
                "10.0.0.0/8",
                "172.16.0.0/12",
                "2001:db8::/32"
            )
        }

        test("invalid trusted proxy CIDR fails at config construction") {
            val ex = shouldThrow<IllegalArgumentException> { config("10.0.0.0/8, not-a-cidr") }
            ex.message.orEmpty() shouldContain "not-a-cidr"
        }
    })
