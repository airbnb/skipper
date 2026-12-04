package com.airbnb.skipper.internal.scheduler

import io.vavr.collection.List
import java.time.Clock
import java.time.Duration

/**
 * How a runtime builds the parts of its scheduler that Skipper's own test harness observes: the
 * in-memory queue, which counts the tasks the process has admitted, the task handlers, and each
 * fetch of the fetch loop.
 *
 * Internal to Skipper and not a supported extension point. The scheduler's concurrency limit
 * relies on the queue counting every task until its handler's future completes; a queue or a
 * handler that behaves differently breaks it. The harness substitutes a recording queue and
 * recording handlers, which change nothing, to check real runs against the scheduler model
 * (formal/tla/trace). The default, [None], builds both as they are.
 */
interface SchedulerInstrumentation {
    /** Builds the in-memory execution queue. */
    fun executionQueue(
        scheduler: Scheduler,
        clock: Clock,
        leaseDuration: Duration,
    ): SchedulerExecutionQueue = SchedulerExecutionQueue(scheduler, clock, leaseDuration)

    /**
     * Runs one fetch of the scheduler manager's fetch loop. [fetch] asks the scheduler for up to
     * [requested] tasks and returns the ones it leased. It is one call however many queries the
     * fetch takes: with fair share, a fetch reads each queue with tasks ready in turn.
     */
    fun fetchRound(
        requested: Int,
        fetch: () -> List<Task<Any>>,
    ): List<Task<Any>> = fetch()

    /** Returns the handler the scheduler manager will call for its task type. */
    fun taskHandler(handler: TaskHandler): TaskHandler = handler

    object None : SchedulerInstrumentation
}
