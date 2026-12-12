package com.airbnb.skipper

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** Result of checking an [ActionCircuitBreaker] before executing an action. */
sealed class CircuitBreakerDecision {
    /** Circuit is closed (or half-open probe allowed); proceed with action execution. */
    object Allow : CircuitBreakerDecision()

    /** Circuit is open; park the workflow and retry after [retryAfter] (optional override). */
    data class Reject(val retryAfter: Duration? = null) : CircuitBreakerDecision()
}

/**
 * SPI for non-blocking circuit breaking on Skipper [Execute] actions calling downstream services.
 *
 * Implementations can wrap Resilience4j, Envoy/Redis shared circuit state, or use the built-in
 * [ConsecutiveFailureActionCircuitBreaker].
 */
interface ActionCircuitBreaker {
    fun beforeExecute(key: String): CircuitBreakerDecision

    fun onSuccess(key: String)

    fun onFailure(
        key: String,
        error: Throwable,
    )
}

/** [ActionCircuitBreaker] that never opens any circuit. */
object NoOpActionCircuitBreaker : ActionCircuitBreaker {
    override fun beforeExecute(key: String): CircuitBreakerDecision = CircuitBreakerDecision.Allow

    override fun onSuccess(key: String) = Unit

    override fun onFailure(
        key: String,
        error: Throwable,
    ) = Unit
}

/**
 * Lightweight, thread-safe per-key [ActionCircuitBreaker] that opens after [failureThreshold]
 * consecutive failures and remains open for [openDuration] before allowing a half-open probe.
 */
class ConsecutiveFailureActionCircuitBreaker(
    private val failureThreshold: Int = 5,
    private val openDuration: Duration = Duration.ofSeconds(30),
    private val clock: Clock = Clock.systemUTC(),
) : ActionCircuitBreaker {
    init {
        require(failureThreshold > 0) { "failureThreshold must be > 0" }
        require(!openDuration.isNegative && !openDuration.isZero) { "openDuration must be positive" }
    }

    private val circuits = ConcurrentHashMap<String, CircuitState>()

    override fun beforeExecute(key: String): CircuitBreakerDecision {
        val state = circuits.computeIfAbsent(key) { CircuitState() }
        return state.beforeExecute(clock.instant(), openDuration)
    }

    override fun onSuccess(key: String) {
        circuits[key]?.onSuccess()
    }

    override fun onFailure(
        key: String,
        error: Throwable,
    ) {
        val state = circuits.computeIfAbsent(key) { CircuitState() }
        state.onFailure(clock.instant(), failureThreshold, openDuration)
    }

    private class CircuitState {
        private var consecutiveFailures = 0
        private var openUntil: Instant? = null
        private var halfOpenProbeInFlight = false

        @Synchronized
        fun beforeExecute(
            now: Instant,
            openDuration: Duration,
        ): CircuitBreakerDecision {
            val until = openUntil ?: return CircuitBreakerDecision.Allow
            if (now.isBefore(until)) {
                val remaining = Duration.between(now, until)
                val wait = if (remaining.isZero || remaining.isNegative) Duration.ofMillis(1) else remaining
                return CircuitBreakerDecision.Reject(wait)
            }
            // Cooldown elapsed: allow a single half-open probe while holding other callers off.
            if (halfOpenProbeInFlight) {
                return CircuitBreakerDecision.Reject(openDuration)
            }
            halfOpenProbeInFlight = true
            return CircuitBreakerDecision.Allow
        }

        @Synchronized
        fun onSuccess() {
            consecutiveFailures = 0
            openUntil = null
            halfOpenProbeInFlight = false
        }

        @Synchronized
        fun onFailure(
            now: Instant,
            failureThreshold: Int,
            openDuration: Duration,
        ) {
            if (halfOpenProbeInFlight) {
                halfOpenProbeInFlight = false
                openUntil = now.plus(openDuration)
                return
            }
            consecutiveFailures++
            if (consecutiveFailures >= failureThreshold) {
                openUntil = now.plus(openDuration)
            }
        }
    }
}
