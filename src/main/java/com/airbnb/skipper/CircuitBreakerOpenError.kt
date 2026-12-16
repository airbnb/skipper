package com.airbnb.skipper

import java.time.Duration

/**
 * Raised by Skipper when an action protected by [CircuitBreaker] is rejected because its
 * downstream circuit is open.
 *
 * Extends [RetryableError] with an explicit [retryDelay] and no [RetryStrategy] so the workflow
 * parks cleanly in the scheduler without blocking worker threads or consuming failure retry budget.
 */
class CircuitBreakerOpenError(
    val circuitKey: String,
    retryDelay: Duration,
) : RetryableError(
        "Circuit breaker open for key '$circuitKey'; retrying after ${retryDelay.toMillis()}ms",
        null,
        retryDelay,
    )
