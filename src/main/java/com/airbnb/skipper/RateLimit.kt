package com.airbnb.skipper

/**
 * Declares a downstream service-calling TPS (transactions per second) rate limit for an [Execute]
 * action method or for all [Execute] methods in an [Actions] class.
 *
 * When a call exceeds [permitsPerSecond], Skipper does not block the worker thread or consume the
 * action's failure [RetryStrategy] budget. Instead, it throws [RateLimitExceededError] (a
 * [RetryableError] with an explicit `retryDelay`), parking the workflow in the scheduler until the
 * next permit window plus optional [jitterMillis].
 */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS)
annotation class RateLimit(
    /**
     * Logical rate-limit bucket key (for example, a downstream service name such as `"lms-service"`).
     * When empty, defaults to `<ActionClassSimpleName>#<methodName>`.
     */
    val key: String = "",
    /** Maximum sustained transactions per second permitted for [key]. Must be > 0. */
    val permitsPerSecond: Double,
    /**
     * Maximum random jitter (in milliseconds) added to the computed `retryAfter` delay to prevent
     * thundering-herd wakeups when many workflows are throttled concurrently.
     */
    val jitterMillis: Long = 50L,
)
