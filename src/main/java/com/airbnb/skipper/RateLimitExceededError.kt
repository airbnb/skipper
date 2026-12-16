package com.airbnb.skipper

import java.time.Duration

/**
 * Raised by Skipper when an action annotated with [RateLimit] is throttled by [ActionRateLimiter].
 *
 * Extends [RetryableError] with an explicit [retryDelay] and no [RetryStrategy] so the workflow
 * parks cleanly in the scheduler without blocking worker threads and without consuming the action's
 * failure retry budget.
 */
class RateLimitExceededError(
    val rateLimitKey: String,
    retryDelay: Duration,
) : RetryableError(
        "Rate limit exceeded for key '$rateLimitKey'; retrying after ${retryDelay.toMillis()}ms",
        null,
        retryDelay,
    )
