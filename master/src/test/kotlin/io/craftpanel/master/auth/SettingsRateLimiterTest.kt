package io.craftpanel.master.auth

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.server.plugins.ratelimit.RateLimiter
import kotlinx.coroutines.test.runTest
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class SettingsRateLimiterTest :
    FunSpec({
        test("consume and exhaust returns remaining tokens and wait time") {
            runTest {
                var now = 1_000L
                val limiter = SettingsRateLimiter(
                    limitProvider = { 3 },
                    refillPeriod = 1.minutes,
                    clock = { now }
                )

                val first = limiter.tryConsume().shouldBeInstanceOf<RateLimiter.State.Available>()
                first.remainingTokens shouldBe 2
                first.limit shouldBe 3

                limiter.tryConsume().shouldBeInstanceOf<RateLimiter.State.Available>().remainingTokens shouldBe 1
                limiter.tryConsume().shouldBeInstanceOf<RateLimiter.State.Available>().remainingTokens shouldBe 0

                val exhausted = limiter.tryConsume().shouldBeInstanceOf<RateLimiter.State.Exhausted>()
                exhausted.toWait shouldBe 20_000.milliseconds
            }
        }

        test("refills proportionally with elapsed time") {
            runTest {
                var now = 0L
                val limiter = SettingsRateLimiter(
                    limitProvider = { 3 },
                    refillPeriod = 1.minutes,
                    clock = { now }
                )
                limiter.tryConsume(3)
                limiter.tryConsume().shouldBeInstanceOf<RateLimiter.State.Exhausted>()

                now += 20_000L
                limiter.tryConsume().shouldBeInstanceOf<RateLimiter.State.Available>().remainingTokens shouldBe 0

                now += 60_000L
                val full = limiter.tryConsume(3).shouldBeInstanceOf<RateLimiter.State.Available>()
                full.remainingTokens shouldBe 0
            }
        }

        test("live limit decrease clamps the bucket and limit increase grants capacity") {
            runTest {
                var now = 0L
                var limit = 5
                val limiter = SettingsRateLimiter(
                    limitProvider = { limit },
                    refillPeriod = 1.minutes,
                    clock = { now }
                )

                limiter.tryConsume(2)
                limit = 2
                val decreased = limiter.tryConsume(1).shouldBeInstanceOf<RateLimiter.State.Available>()
                decreased.remainingTokens shouldBe 1
                decreased.limit shouldBe 2

                limit = 6
                val increased = limiter.tryConsume(1).shouldBeInstanceOf<RateLimiter.State.Available>()
                // Previous remaining 1 + granted 4 extra capacity, then consumed 1.
                increased.remainingTokens shouldBe 4
                increased.limit shouldBe 6
            }
        }

        test("refillAtTimeMillis is when the bucket becomes full") {
            runTest {
                var now = 0L
                val limiter = SettingsRateLimiter(
                    limitProvider = { 4 },
                    refillPeriod = 1.minutes,
                    clock = { now }
                )

                val state = limiter.tryConsume(1).shouldBeInstanceOf<RateLimiter.State.Available>()
                state.remainingTokens shouldBe 3
                // 1 missing of 4 over 60s => full in 15s.
                state.refillAtTimeMillis shouldBe 15_000L

                val atFull = limiter.tryConsume(3).shouldBeInstanceOf<RateLimiter.State.Available>()
                atFull.remainingTokens shouldBe 0
                atFull.refillAtTimeMillis shouldBe 60_000L

                now = 60_000L
                val reset = limiter.tryConsume(0).shouldBeInstanceOf<RateLimiter.State.Available>()
                reset.remainingTokens shouldBe 4
                reset.refillAtTimeMillis shouldBe 60_000L
            }
        }

        test("exhausted toWait reflects fractional refill") {
            runTest {
                var now = 0L
                val limiter = SettingsRateLimiter(
                    limitProvider = { 1 },
                    refillPeriod = 1.minutes,
                    clock = { now }
                )
                limiter.tryConsume(1)
                val exhausted = limiter.tryConsume(1).shouldBeInstanceOf<RateLimiter.State.Exhausted>()
                exhausted.toWait shouldBe 60.seconds

                now += 30_000L
                val half = limiter.tryConsume(1).shouldBeInstanceOf<RateLimiter.State.Exhausted>()
                half.toWait shouldBe 30_000.milliseconds
            }
        }
    })
