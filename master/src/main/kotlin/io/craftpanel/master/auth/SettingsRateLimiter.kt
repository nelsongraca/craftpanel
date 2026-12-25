package io.craftpanel.master.auth

import io.ktor.server.plugins.ratelimit.RateLimiter
import io.ktor.util.date.getTimeMillis
import kotlin.math.ceil
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * A [RateLimiter] whose refill rate follows a live limit provider (DB-backed settings) instead of
 * freezing the limit at startup.
 *
 * The bucket refills continuously and proportionally at `limit / refillPeriod`. On every
 * [tryConsume] the live limit is re-read:
 * - when the limit decreases, tokens are clamped to the new limit (no borrowing above it);
 * - when the limit increases, the extra capacity is granted immediately.
 *
 * [RateLimiter.State.Available.refillAtTimeMillis] is the time the bucket will be full, which lets
 * Ktor's cache-eviction job drop the limiter without discarding non-full state (a fresh limiter
 * starts full).
 */
class SettingsRateLimiter(private val limitProvider: () -> Int, private val refillPeriod: Duration = 1.minutes, private val clock: () -> Long = { getTimeMillis() }) : RateLimiter {

    private val lock = Any()
    private var currentLimit: Int = limitProvider().coerceAtLeast(1)
    private var tokens: Double = currentLimit.toDouble()
    private var lastUpdateMillis: Long = clock()

    override suspend fun tryConsume(tokens: Int): RateLimiter.State = synchronized(lock) {
        val now = clock()
        val newLimit = limitProvider().coerceAtLeast(1)
        val periodMillis = refillPeriod.inWholeMilliseconds.coerceAtLeast(1L)
        val elapsed = (now - lastUpdateMillis).coerceAtLeast(0L)

        // Refill using the limit that was in effect for the elapsed interval, then apply any change.
        var available = this.tokens + elapsed.toDouble() * currentLimit.toDouble() / periodMillis.toDouble()
        available = available.coerceAtMost(currentLimit.toDouble())
        if (newLimit > currentLimit) {
            available = (available + (newLimit - currentLimit)).coerceAtMost(newLimit.toDouble())
        }
        available = available.coerceAtMost(newLimit.toDouble()).coerceAtLeast(0.0)
        currentLimit = newLimit
        lastUpdateMillis = now

        val requested = tokens.coerceAtLeast(0)
        if (available >= requested) {
            val remaining = available - requested
            this.tokens = remaining
            val missingForFull = (newLimit - remaining).coerceAtLeast(0.0)
            val refillInMillis = ceil(missingForFull * periodMillis / newLimit).toLong().coerceAtLeast(0L)
            RateLimiter.State.Available(
                remainingTokens = remaining.toInt(),
                limit = newLimit,
                refillAtTimeMillis = now + refillInMillis
            )
        } else {
            this.tokens = available
            val deficit = (requested - available).coerceAtLeast(0.0)
            val waitMillis = ceil(deficit * periodMillis / newLimit).toLong().coerceAtLeast(1L)
            RateLimiter.State.Exhausted(waitMillis.milliseconds)
        }
    }
}
