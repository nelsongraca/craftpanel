package io.craftpanel.master.service

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class BedrockRoutingTest :
    FunSpec({

        test("disabled ignores the port and extra ports") {
            validateBedrockSignalling(
                enabled = false,
                signallingPort = 25565,
                listenPort = 25565,
                extraPorts = listOf(BedrockPortMapping(25565, "BOTH"))
            )
        }

        test("enabled requires a port in 1..65535") {
            shouldThrow<UnprocessableException> {
                validateBedrockSignalling(true, null, 25565, emptyList())
            }
            shouldThrow<UnprocessableException> {
                validateBedrockSignalling(true, 65536, 25565, emptyList())
            }
            shouldThrow<UnprocessableException> {
                validateBedrockSignalling(true, 0, 25565, emptyList())
            }
        }

        test("enabled rejects the Java listen port") {
            shouldThrow<UnprocessableException> {
                validateBedrockSignalling(true, 25565, 25565, emptyList())
            }
        }

        test("enabled rejects a TCP or BOTH extra port on the signalling port but allows UDP") {
            validateBedrockSignalling(true, 19132, 25565, listOf(BedrockPortMapping(19132, "UDP")))
            shouldThrow<UnprocessableException> {
                validateBedrockSignalling(true, 19132, 25565, listOf(BedrockPortMapping(19132, "TCP")))
            }
            shouldThrow<UnprocessableException> {
                validateBedrockSignalling(true, 19132, 25565, listOf(BedrockPortMapping(19132, "BOTH")))
            }
            validateBedrockSignalling(true, 19132, 25565, listOf(BedrockPortMapping(19133, "TCP")))
        }
    })
