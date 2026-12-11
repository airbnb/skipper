package com.airbnb.skipper

import java.time.Clock
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min

/** Result of attempting to acquire a single permit from an [ActionRateLimiter]. */
sealed class RateLimitDecision {
    /** Permit granted; the action may proceed immediately. */
    object Allowed : RateLimitDecision()

    /**
     * Permit denied; the caller should park the workflow and retry after [retryAfter].
     */
    data class Throttled(val retryAfter: Duration) : RateLimitDecision()

    companion object {
        @JvmStatic
        fun allowed(): RateLimitDecision = Allowed

        @JvmStatic
        fun throttled(retryAfter: Duration): RateLimitDecision = Throttled(retryAfter)
    }
}

/**
 * SPI for non-blocking rate limiting of Skipper [Execute] actions calling downstream services.
 *
 * Implementations must be thread-safe and non-blocking: rather than sleeping on the worker thread,
 * they return [RateLimitDecision.Throttled] so Skipper can park the workflow in the scheduler.
 * Plug in a distributed implementation (e.g. Redis-backed) via [SkipperConfig.actionRateLimiter]
 * for cluster-wide TPS enforcement, or use the built-in [TokenBucketActionRateLimiter] for
 * per-node TPS limits.
 */
fun interface ActionRateLimiter {
    fun tryAcquire(
        key: String,
        permitsPerSecond: Double,
    ): RateLimitDecision
}

/** [ActionRateLimiter] that always allows every call. */
object NoOpActionRateLimiter : ActionRateLimiter {
    override fun tryAcquire(
        key: String,
        permitsPerSecond: Double,
    ): RateLimitDecision = RateLimitDecision.Allowed
}

/**
 * Thread-safe, per-key in-memory token bucket [ActionRateLimiter] with zero external dependencies.
 *
 * Refills tokens continuously at [permitsPerSecond] up to a burst capacity of
 * `max(1.0, permitsPerSecond)` tokens.
 */
class TokenBucketActionRateLimiter(
    private val clock: Clock = Clock.systemUTC(),
) : ActionRateLimiter {
    private val buckets = ConcurrentHashMap<String, Bucket>()

    override fun tryAcquire(
        key: String,
        permitsPerSecond: Double,
    ): RateLimitDecision {
        require(key.isNotBlank()) { "Rate-limit key must not be blank" }
        require(permitsPerSecond > 0.0 && permitsPerSecond.isFinite()) {
            "permitsPerSecond must be finite and > 0, got $permitsPerSecond"
        }
        val bucket = buckets.computeIfAbsent(key) { Bucket(clock.nanos(), permitsPerSecond) }
        return bucket.tryConsume(clock.nanos(), permitsPerSecond)
    }

    private fun Clock.nanos(): Long {
        val instant = instant()
        return instant.epochSecond * NANOS_PER_SECOND + instant.nano
    }

    private class Bucket(
        private var lastRefillNanos: Long,
        initialPermitsPerSecond: Double,
    ) {
        private var availableTokens: Double = max(1.0, initialPermitsPerSecond)

        @Synchronized
        fun tryConsume(
            nowNanos: Long,
            permitsPerSecond: Double,
        ): RateLimitDecision {
            val capacity = max(1.0, permitsPerSecond)
            val elapsedNanos = max(0L, nowNanos - lastRefillNanos)
            if (elapsedNanos > 0L) {
                val replenished = (elapsedNanos.toDouble() / NANOS_PER_SECOND) * permitsPerSecond
                availableTokens = min(capacity, availableTokens + replenished)
                lastRefillNanos = nowNanos
            }
            if (availableTokens >= 1.0) {
                availableTokens -= 1.0
                return RateLimitDecision.Allowed
            }
            val deficit = 1.0 - availableTokens
            val waitNanos = max(1_000_000L, ((deficit / permitsPerSecond) * NANOS_PER_SECOND).toLong())
            return RateLimitDecision.Throttled(Duration.ofNanos(waitNanos))
        }
    }

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000L
    }
}
