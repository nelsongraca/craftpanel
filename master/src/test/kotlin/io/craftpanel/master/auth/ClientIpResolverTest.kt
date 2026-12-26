package io.craftpanel.master.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.net.InetAddress

class ClientIpResolverTest :
    FunSpec({
        test("untrusted direct peer ignores spoofed X-Forwarded-For") {
            val resolver = ClientIpResolver(listOf("10.0.0.0/8"))

            resolver.resolve("198.51.100.10", listOf("203.0.113.9")) shouldBe "198.51.100.10"
            resolver.resolve("198.51.100.10", listOf("203.0.113.9, 10.0.0.1")) shouldBe "198.51.100.10"
        }

        test("empty trusted proxy list ignores X-Forwarded-For") {
            val resolver = ClientIpResolver(emptyList())

            resolver.resolve("198.51.100.10", listOf("203.0.113.9")) shouldBe "198.51.100.10"
        }

        test("invalid direct peer is returned unchanged and ignores X-Forwarded-For") {
            val resolver = ClientIpResolver(listOf("10.0.0.0/8"))

            resolver.resolve("not-an-ip", listOf("203.0.113.9")) shouldBe "not-an-ip"
            resolver.resolve("localhost", listOf("203.0.113.9")) shouldBe "localhost"
        }

        test("trusted direct peer with spoofed leading values selects the real client") {
            val resolver = ClientIpResolver(listOf("10.0.0.0/8"))

            resolver.resolve(
                directPeer = "10.0.0.1",
                xForwardedForHeaders = listOf("203.0.113.9, 198.51.100.1, 10.0.0.1")
            ) shouldBe "198.51.100.1"

            resolver.resolve(
                directPeer = "10.0.0.1",
                xForwardedForHeaders = listOf("203.0.113.99, 198.51.100.1, 10.0.0.1")
            ) shouldBe "198.51.100.1"
        }

        test("trusted direct peer walks a multi-proxy chain right-to-left") {
            val resolver = ClientIpResolver(listOf("10.0.0.0/8", "172.16.0.0/12"))

            resolver.resolve(
                directPeer = "172.16.0.5",
                xForwardedForHeaders = listOf("203.0.113.9, 198.51.100.2, 10.0.0.1, 172.16.0.2")
            ) shouldBe "198.51.100.2"
        }

        test("multiple X-Forwarded-For header values are combined") {
            val resolver = ClientIpResolver(listOf("10.0.0.0/8"))

            resolver.resolve(
                directPeer = "10.0.0.1",
                xForwardedForHeaders = listOf("203.0.113.9, 198.51.100.7", "10.0.0.2")
            ) shouldBe "198.51.100.7"
        }

        test("all trusted hops return the leftmost valid hop") {
            val resolver = ClientIpResolver(listOf("10.0.0.0/8"))

            resolver.resolve(
                directPeer = "10.0.0.2",
                xForwardedForHeaders = listOf("10.0.0.1, 10.0.0.3")
            ) shouldBe "10.0.0.1"
        }

        test("malformed entries are ignored without DNS resolution and fall back safely") {
            val resolver = ClientIpResolver(listOf("10.0.0.0/8"))

            resolver.resolve(
                directPeer = "10.0.0.1",
                xForwardedForHeaders = listOf("attacker.example, 198.51.100.7, 10.0.0.1")
            ) shouldBe "198.51.100.7"

            resolver.resolve(
                directPeer = "10.0.0.1",
                xForwardedForHeaders = listOf("localhost, 1.2.3, 10.0.0.1")
            ) shouldBe "10.0.0.1"

            resolver.resolve(
                directPeer = "10.0.0.1",
                xForwardedForHeaders = listOf("198.51.100.7, not-an-ip, 10.0.0.1")
            ) shouldBe "198.51.100.7"
        }

        test("supports IPv4 CIDR, bare IPv4, IPv6 CIDR, bare IPv6, and normalizes output") {
            ClientIpResolver(listOf("192.0.2.0/24"))
                .resolve("192.0.2.5", listOf("198.51.100.1")) shouldBe "198.51.100.1"

            ClientIpResolver(listOf("192.0.2.5"))
                .resolve("192.0.2.5", listOf("198.51.100.1")) shouldBe "198.51.100.1"
            ClientIpResolver(listOf("192.0.2.5"))
                .resolve("192.0.2.6", listOf("198.51.100.1")) shouldBe "192.0.2.6"

            ClientIpResolver(listOf("2001:db8::/32"))
                .resolve("2001:0db8:0000:0000::0005", listOf("198.51.100.1")) shouldBe "198.51.100.1"

            ClientIpResolver(listOf("2001:db8::1"))
                .resolve("2001:0db8::1", listOf("198.51.100.1")) shouldBe "198.51.100.1"
            ClientIpResolver(listOf("2001:db8::1"))
                .resolve("2001:db8::2", listOf("198.51.100.1")) shouldBe InetAddress.ofLiteral("2001:db8::2").hostAddress

            val resolver = ClientIpResolver(emptyList())
            resolver.resolve("2001:0db8:0000:0000::0001", emptyList()) shouldBe
                resolver.resolve("2001:db8::1", emptyList())
        }

        test("invalid CIDR entries fail fast with a clear error") {
            listOf("not-an-ip", "10.0.0.0/33", "10.0.0.0/-1", "10.0.0.0/", "10.0.0.0/8/2", "::/129", "").forEach { entry ->
                val ex = shouldThrow<IllegalArgumentException> { ClientIpResolver(listOf(entry)) }
                ex.message.orEmpty() shouldContain "trusted proxy CIDR"
            }
        }
    })
