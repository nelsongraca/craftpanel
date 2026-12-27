package io.craftpanel.master.grpc.handlers

import io.craftpanel.master.service.TraefikStatus
import io.craftpanel.master.service.TraefikStatusStore
import io.craftpanel.proto.agentMessage
import io.craftpanel.proto.nodeStateSnapshot
import io.craftpanel.proto.traefikStatusUpdate
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.uuid.Uuid

class TraefikStatusHandlerTest :
    FunSpec({

        test("live update stores running, update and port") {
            val store = TraefikStatusStore()
            val handler = TraefikStatusHandler(store)

            handler.handle(
                agentMessage {
                    nodeId = "node-1"
                    traefikStatus = traefikStatusUpdate {
                        running = true
                        updateAvailable = true
                        httpPort = 19443
                    }
                },
                "node-1"
            )

            store.get("node-1") shouldBe TraefikStatus(running = true, updateAvailable = true, httpPort = 19443)
        }

        test("snapshot seeds the status and falls back to default port when absent") {
            val store = TraefikStatusStore()
            val handler = TraefikStatusHandler(store)

            handler.handleSnapshot(
                nodeStateSnapshot {
                    traefikRunning = true
                    traefikUpdateAvailable = true
                    traefikHttpPort = 19132
                },
                "node-2"
            )

            store.get("node-2") shouldBe TraefikStatus(running = true, updateAvailable = true, httpPort = 19132)
        }

        test("reservedPorts defaults to 19132 then uses the reported custom port") {
            val store = TraefikStatusStore()
            val nodeId = Uuid.random()

            store.reservedPorts(nodeId) shouldBe setOf(19132)
            store.update(nodeId.toString(), TraefikStatus(running = true, updateAvailable = false, httpPort = 19443))
            store.reservedPorts(nodeId) shouldBe setOf(19443)
        }

        test("clear drops the node status") {
            val store = TraefikStatusStore()
            store.update("node-3", TraefikStatus(running = true, updateAvailable = true))

            TraefikStatusHandler(store).clear("node-3")

            store.get("node-3") shouldBe null
        }
    })
