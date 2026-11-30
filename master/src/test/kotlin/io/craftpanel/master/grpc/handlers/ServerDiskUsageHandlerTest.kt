package io.craftpanel.master.grpc.handlers

import io.craftpanel.master.domain.AgentEvent
import io.craftpanel.proto.agentMessage
import io.craftpanel.proto.serverDiskUsageUpdate
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield

class ServerDiskUsageHandlerTest :
    FunSpec({

        fun handler(events: MutableSharedFlow<AgentEvent>) = ServerDiskUsageHandler(events)

        test("maps the sampled size into a disk usage event") {
            runTest {
                val events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 4)
                val collected = mutableListOf<AgentEvent>()
                val job = launch {
                    events.collect { collected.add(it) }
                }
                yield()

                handler(events).handle(
                    agentMessage {
                        diskUsage = serverDiskUsageUpdate {
                            serverId = "srv-1"
                            usedBytes = 1_048_576
                        }
                    }
                )
                yield()

                val event = collected.filterIsInstance<AgentEvent.ServerDiskUsageEvent>().single()
                event.serverId shouldBe "srv-1"
                event.usedBytes shouldBe 1_048_576
                job.cancel()
            }
        }

        test("ignores a message of another type") {
            runTest {
                val events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 4)
                val collected = mutableListOf<AgentEvent>()
                val job = launch {
                    events.collect { collected.add(it) }
                }
                yield()

                handler(events).handle(agentMessage { })

                collected shouldBe emptyList()
                job.cancel()
            }
        }
    })
