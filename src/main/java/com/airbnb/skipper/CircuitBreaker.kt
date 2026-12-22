package com.airbnb.skipper

/**
 * Marks an [Execute] action method or [Actions] class as protected by [ActionCircuitBreaker].
 *
 * When the circuit for [key] is open, Skipper parks the workflow in the scheduler using
 * [CircuitBreakerOpenError] (a [RetryableError] with explicit `retryDelay`) instead of invoking
 * the downstream action or consuming the action's [RetryStrategy] failure budget.
 */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS)
annotation class CircuitBreaker(
    /** Logical circuit key (e.g. `"lms-service"`). Defaults to `<ActionClassSimpleName>#<methodName>`. */
    val key: String = "",
    /** Default retry delay in milliseconds when the circuit is open and the breaker does not supply one. */
    val retryAfterMillis: Long = 5_000L,
    /** Random jitter in milliseconds added to `retryAfter` to stagger wakeups. */
    val jitterMillis: Long = 250L,
)
