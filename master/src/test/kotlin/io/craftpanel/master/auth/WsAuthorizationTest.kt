package io.craftpanel.master.auth

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.time.Duration.Companion.seconds

class WsAuthorizationTest :
    FunSpec({

        test("revalidatePeriodically fails closed when the check throws") {
            runTest {
                var revoked = false
                val job = revalidatePeriodically(
                    interval = 1.seconds,
                    check = { error("database unavailable") },
                    onRevoked = { revoked = true }
                )

                advanceTimeBy(1.seconds)
                runCurrent()

                revoked shouldBe true
                job.isCompleted shouldBe true
            }
        }

        test("revalidatePeriodically stays alive while the check passes") {
            runTest {
                var checks = 0
                var revoked = false
                val job = revalidatePeriodically(
                    interval = 1.seconds,
                    check = {
                        checks++
                        true
                    },
                    onRevoked = { revoked = true }
                )

                advanceTimeBy(2.seconds)
                runCurrent()

                checks shouldBe 2
                revoked shouldBe false
                job.cancel()
            }
        }
    })
