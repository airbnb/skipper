package com.airbnb.skipper

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TokenBucketActionRateLimiterTest {
    private class MutableClock(private var now: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneId.of("UTC")

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = now

        fun advance(duration: Duration) {
            now = now.plus(duration)
        }
    }

    @Test
    fun allowsBurstUpToPermitsPerSecondThenThrottles() {
        val clock = MutableClock(Instant.parse("2026-12-11T00:00:00Z"))
        val limiter = TokenBucketActionRateLimiter(clock)

        assertEquals(RateLimitDecision.Allowed, limiter.tryAcquire("lms-service", 2.0))
        assertEquals(RateLimitDecision.Allowed, limiter.tryAcquire("lms-service", 2.0))

        val throttled = limiter.tryAcquire("lms-service", 2.0)
        assertTrue(throttled is RateLimitDecision.Throttled)
        val retryAfter = (throttled as RateLimitDecision.Throttled).retryAfter
        assertEquals(500L, retryAfter.toMillis())
    }

    @Test
    fun refillsTokensAsClockAdvances() {
        val clock = MutableClock(Instant.parse("2026-12-11T00:00:00Z"))
        val limiter = TokenBucketActionRateLimiter(clock)

        assertEquals(RateLimitDecision.Allowed, limiter.tryAcquire("ledger", 1.0))
        assertTrue(limiter.tryAcquire("ledger", 1.0) is RateLimitDecision.Throttled)

        clock.advance(Duration.ofMillis(500))
        assertTrue(limiter.tryAcquire("ledger", 1.0) is RateLimitDecision.Throttled)

        clock.advance(Duration.ofMillis(500))
        assertEquals(RateLimitDecision.Allowed, limiter.tryAcquire("ledger", 1.0))
    }

    @Test
    fun tracksKeysIndependently() {
        val clock = MutableClock(Instant.parse("2026-12-11T00:00:00Z"))
        val limiter = TokenBucketActionRateLimiter(clock)

        assertEquals(RateLimitDecision.Allowed, limiter.tryAcquire("service-a", 1.0))
        assertTrue(limiter.tryAcquire("service-a", 1.0) is RateLimitDecision.Throttled)
        assertEquals(RateLimitDecision.Allowed, limiter.tryAcquire("service-b", 1.0))
    }

    @Test
    fun rejectsBlankKeyOrNonPositiveTps() {
        val limiter = TokenBucketActionRateLimiter()

        assertThrows(IllegalArgumentException::class.java) {
            limiter.tryAcquire(" ", 10.0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            limiter.tryAcquire("svc", 0.0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            limiter.tryAcquire("svc", -5.0)
        }
    }
}
