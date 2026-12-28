package com.airbnb.skipper.internal.scheduler

import com.airbnb.skipper.FeatureGate
import com.airbnb.skipper.SkipperAnnotationNames.UTC_CLOCK
import com.airbnb.skipper.internal.SkipperEngine
import io.vavr.control.Option
import java.time.Clock
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import javax.inject.Inject
import javax.inject.Named
import org.slf4j.LoggerFactory

/**
 * This simple handler will schedule a workflow execution when a workflow instance has expired. The
 * actual expiration of the workflow is done at the workflow execution flow, this handler will only
 * take care of scheduling the execution. A workflow that already finished, or is compensating, has
 * nothing left to time out, so its timeout is dropped without scheduling anything.
 */
class ExecutionTimeoutHandler
    @Inject
    constructor(
        private val scheduler: Scheduler,
        private val skipperEngine: SkipperEngine,
        @Named(UTC_CLOCK) private val clock: Clock,
        private val featureGate: FeatureGate,
    ) : TaskHandler {
        override fun handle(
            task: Task<*>,
            executorService: ExecutorService,
        ): CompletableFuture<Option<Instant>> {
            log.info("handling execution timeout for task: {}", task)
            val workflowId = task.dedupToken
            val workflow = skipperEngine.getWorkflow(workflowId)
            if (workflow.isEmpty) {
                log.warn("unable to find workflow instance for workflow expiration: {}", workflowId)
                return CompletableFuture.completedFuture(Option.none())
            }
            val status = workflow.get().status
            if (status.isTerminal() || status.isCompensationInProgress()) {
                // The workflow finished, or is compensating, before its timeout. A run scheduled now
                // would find nothing to time out, write the finished instance again and notify its
                // callback handler a second time, so the timeout ends here.
                log.info(
                    "workflow instance {} is already {}; dropping its execution timeout",
                    workflowId,
                    status,
                )
                return CompletableFuture.completedFuture(Option.none())
            }
            val timeoutTime = workflow.get().timeoutTime
            if (timeoutTime == null) {
                log.warn("workflow instance does not have a timeout time: {}", workflowId)
                return CompletableFuture.completedFuture(Option.none())
            }
            if (timeoutTime.isAfter(clock.instant())) {
                log.warn(
                    "workflow instance has not expired yet: {}. delaying expiration until {}",
                    workflowId,
                    timeoutTime,
                )
                return CompletableFuture.completedFuture(Option.of(timeoutTime))
            }
            scheduler.schedule(
                ScheduleRequest.builder<Any?>()
                    .id(workflowId)
                    .dedupToken(workflowId)
                    .payload(null)
                    .type(Task.Type.WORKFLOW)
                    .queue(task.queue)
                    .honorActiveLeaseWhenOverwriting(true)
                    .bumpVersionWhenHonoringLease(
                        featureGate.isEnabled(FeatureGate.Keys.BUMP_TASK_VERSION_ON_HONORED_LEASE),
                    )
                    .build(),
            )
            log.info("scheduled workflow execution for expired workflow: {}", workflowId)
            return CompletableFuture.completedFuture(Option.none())
        }

        companion object {
            private val log = LoggerFactory.getLogger(ExecutionTimeoutHandler::class.java)
        }
    }
