package com.airbnb.skipper.integtest

import com.airbnb.skipper.Actions
import com.airbnb.skipper.Execute
import com.airbnb.skipper.NonRetryableError
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowCallbackHandler
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.WorkflowMethod
import com.airbnb.skipper.WorkflowOptions
import com.airbnb.skipper.api.WorkflowInstanceView
import com.airbnb.skipper.internal.SkipperSchedulerManager
import com.airbnb.skipper.testutils.MutableClock
import com.airbnb.skipper.testutils.TestHelper
import com.airbnb.skipper.testutils.TestRuntime
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

/**
 * A workflow started with an execution timeout keeps its timeout task after it finishes. When that
 * task comes due the workflow has nothing left to time out: the stored instance must stay as it is
 * and the callback handler must not hear about the same outcome twice.
 */
@Execution(ExecutionMode.SAME_THREAD)
class ExecutionTimeoutAfterCompletionTest {
    open class QuickWorkflow : Workflow() {
        private val actions = actions(QuickActions::class.java)

        @WorkflowMethod
        open fun succeed(name: String): String = "hello $name"

        @WorkflowMethod
        open fun fail() {
            actions.fail()
        }
    }

    open class QuickActions : Actions() {
        @Execute
        open fun fail(): Unit = throw NonRetryableError("the workflow fails before its timeout")
    }

    open class CountingHandler : WorkflowCallbackHandler {
        val successes = AtomicInteger()
        val errors = AtomicInteger()
        val timeouts = AtomicInteger()

        override fun onSuccess(workflowInstance: WorkflowInstanceView) {
            successes.incrementAndGet()
        }

        override fun onNonRetryableError(
            workflowInstance: WorkflowInstanceView,
            error: Throwable?
        ) {
            errors.incrementAndGet()
        }

        override fun onWorkflowInWaitingStatus(workflowInstance: WorkflowInstanceView) {}

        override fun onWorkflowTimeout(workflowInstance: WorkflowInstanceView) {
            timeouts.incrementAndGet()
        }
    }

    private lateinit var deps: TestRuntime
    private lateinit var clock: MutableClock
    private lateinit var schedulerManager: SkipperSchedulerManager
    private lateinit var handler: CountingHandler
    private lateinit var workflowId: String
    private lateinit var helper: TestHelper

    @BeforeEach
    fun setUp() {
        deps = TestRuntime()
        clock = MutableClock(Clock.systemUTC())
        deps.clock = clock
        deps.config.workflowOptions = WorkflowOptions(executionTimeout = EXECUTION_TIMEOUT)
        handler = CountingHandler()
        deps.addBinding(CountingHandler::class.java, handler)
        schedulerManager = deps.schedulerManager
        schedulerManager.start()
        workflowId = UUID.randomUUID().toString()
        helper = TestHelper(deps.skipperEngine, deps.scheduler, workflowId)
    }

    @AfterEach
    fun tearDown() {
        schedulerManager.forceStop()
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun timeoutComingDueAfterTheWorkflowCompletedChangesNothing() {
        assertThat(workflow().succeed("x")).isEqualTo("hello x")
        helper.waitForExecutionFlowToFinish()
        val completed = deps.workflowStore.getWorkflow(workflowId).get()
        assertThat(completed.status).isEqualTo(WorkflowInstance.Status.COMPLETED)
        assertThat(handler.successes.get()).isEqualTo(1)

        letTheTimeoutComeDue()

        val afterTimeout = deps.workflowStore.getWorkflow(workflowId).get()
        assertThat(afterTimeout.status).isEqualTo(WorkflowInstance.Status.COMPLETED)
        assertThat(afterTimeout.version).isEqualTo(completed.version)
        assertThat(handler.successes.get()).isEqualTo(1)
        assertThat(handler.timeouts.get()).isEqualTo(0)
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun timeoutComingDueAfterTheWorkflowFailedChangesNothing() {
        assertThatThrownBy { workflow().fail() }.isInstanceOf(NonRetryableError::class.java)
        helper.waitForExecutionFlowToFinish()
        val failed = deps.workflowStore.getWorkflow(workflowId).get()
        assertThat(failed.status).isEqualTo(WorkflowInstance.Status.ERROR)
        assertThat(handler.errors.get()).isEqualTo(1)

        letTheTimeoutComeDue()

        val afterTimeout = deps.workflowStore.getWorkflow(workflowId).get()
        assertThat(afterTimeout.status).isEqualTo(WorkflowInstance.Status.ERROR)
        assertThat(afterTimeout.version).isEqualTo(failed.version)
        assertThat(handler.errors.get()).isEqualTo(1)
        assertThat(handler.timeouts.get()).isEqualTo(0)
    }

    private fun workflow(): QuickWorkflow =
        deps.workflowFactory
            .builder(QuickWorkflow::class.java, workflowId)
            .callbackHandler(CountingHandler::class.java)
            .build()

    /**
     * Jumps the clock past the execution timeout and waits until the timeout task has been handled
     * and any workflow run it asked for has finished.
     */
    private fun letTheTimeoutComeDue() {
        val timeoutTaskId = "$workflowId:timeout"
        assertThat(deps.scheduler.getTask<Any>(timeoutTaskId).isDefined).isTrue()
        clock.fastForward(EXECUTION_TIMEOUT.plusMinutes(1))
        helper.waitForCondition { deps.scheduler.getTask<Any>(timeoutTaskId).isEmpty }
        helper.waitForExecutionFlowToFinish()
    }

    private companion object {
        val EXECUTION_TIMEOUT: Duration = Duration.ofHours(1)
    }
}
