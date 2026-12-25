package io.craftpanel.agent.desired

import io.craftpanel.proto.ServerDesiredState
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class DesiredStateStoreTest :
    FunSpec({

        test("upsert creates and updates atomically, returning the new value") {
            val store = DesiredStateStore()

            val created = store.upsert("srv-1") { it.copy(desired = ServerDesiredState.Desired.RUNNING) }
            created.desired shouldBe ServerDesiredState.Desired.RUNNING
            store.get("srv-1").desired shouldBe ServerDesiredState.Desired.RUNNING

            val updated = store.upsert("srv-1") { it.copy(desired = ServerDesiredState.Desired.STOPPED) }
            updated.desired shouldBe ServerDesiredState.Desired.STOPPED
            store.get("srv-1").desired shouldBe ServerDesiredState.Desired.STOPPED
        }

        test("updateIfPresent updates an existing key and returns null without creating after remove") {
            val store = DesiredStateStore()

            store.updateIfPresent("srv-1") { it.copy(desired = ServerDesiredState.Desired.RUNNING) } shouldBe null
            store.contains("srv-1") shouldBe false

            store.upsert("srv-1") { it.copy(desired = ServerDesiredState.Desired.RUNNING) }
            val updated = store.updateIfPresent("srv-1") { it.copy(desired = ServerDesiredState.Desired.STOPPED) }
            updated?.desired shouldBe ServerDesiredState.Desired.STOPPED

            store.remove("srv-1")
            store.updateIfPresent("srv-1") { it.copy(desired = ServerDesiredState.Desired.RUNNING) } shouldBe null
            store.contains("srv-1") shouldBe false
        }

        test("generation starts at 0 and advanceGeneration increments monotonically") {
            val store = DesiredStateStore()

            store.generation("srv-1") shouldBe 0L
            store.advanceGeneration("srv-1") shouldBe 1L
            store.advanceGeneration("srv-1") shouldBe 2L
            store.generation("srv-1") shouldBe 2L
            store.generation("srv-other") shouldBe 0L
        }
    })
