package com.airbnb.skipper.integtest

import com.airbnb.skipper.Actions
import com.airbnb.skipper.Execute
import com.airbnb.skipper.FixedRetryStrategy
import com.airbnb.skipper.NonRetryableError
import com.airbnb.skipper.PersistentRetryStrategy
import com.airbnb.skipper.RetriesExhaustedError
import com.airbnb.skipper.RetryableError
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowCallbackHandler
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.WorkflowMethod
import com.airbnb.skipper.internal.api.WaitSignal
import com.airbnb.skipper.internal.scheduler.Task
import com.airbnb.skipper.testutils.TestRequestContext
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

/**
 * What a [WorkflowCallbackHandler] is told, and what happens to the workflow when the handler
 * itself throws. Runs on a real runtime with the default feature gates.
 */
@Execution(ExecutionMode.SAME_THREAD)
@Timeout(value = 2, unit = TimeUnit.MINUTES)
class CallbackHandlerTest {
    open class CallbackWorkflow : Workflow() {
        private val actions = actions(CallbackActions::class.java)

        @WorkflowMethod
        open fun succeed(): String = actions.succeed()

        @WorkflowMethod
        open fun fail(): String = actions.fail()

        @WorkflowMethod(returnType = String::class)
        open fun park(): CompletableFuture<String> {
            waitUntil({ false }, Duration.ofHours(1))
            return CompletableFuture.completedFuture("resumed")
        }

        @WorkflowMethod
        open fun failOnceThenSucceed(): String = actions.failOnceThenSucceed()

        @WorkflowMethod
        open fun exhaustRetries(): String = actions.alwaysUnavailable()
    }

    open class CallbackActions : Actions() {
        @Inject
        private lateinit var journal: Journal

        val retryOnceImmediately = FixedRetryStrategy(Duration.ZERO, 1)
        val persistentRetryOnce = PersistentRetryStrategy.of(FixedRetryStrategy(Duration.ZERO, 1))

        @Execute
        open fun succeed(): String {
            journal.add("succeed")
            return "done"
        }

        @Execute
        open fun fail(): String {
            journal.add("fail")
            throw NonRetryableError("payment declined")
        }

        @Execute(retryStrategy = "retryOnceImmediately")
        open fun failOnceThenSucceed(): String {
            journal.add("failOnceThenSucceed")
            if (journal.count("failOnceThenSucceed") == 1) {
                throw RetryableError("try again")
            }
            return "second time lucky"
        }

        @Execute(retryStrategy = "persistentRetryOnce")
        open fun alwaysUnavailable(): String {
            journal.add("alwaysUnavailable")
            throw RetryableError("still unavailable")
        }
    }

    private val journal = Journal()
    private val handler = RecordingCallbackHandler()
    private val basicHandler = BasicRecordingCallbackHandler()
    private lateinit var runtime: EndToEndRuntime
    private lateinit var workflowId: String

    @BeforeEach
    fun setUp() {
        runtime =
            EndToEndRuntime { deps ->
                deps.addBinding(Journal::class.java, journal)
                deps.addBinding(RecordingCallbackHandler::class.java, handler)
                deps.addBinding(BasicRecordingCallbackHandler::class.java, basicHandler)
                // Small, so a task that keeps failing is given up on within the test.
                deps.config.schedulerTaskMaxRetries = 3
            }
        runtime.start()
        workflowId = UUID.randomUUID().toString()
    }

    @AfterEach
    fun tearDown() {
        runtime.stop()
    }

    private fun workflow(callbackHandler: Class<out WorkflowCallbackHandler> = RecordingCallbackHandler::class.java): CallbackWorkflow =
        runtime.workflowFactory
            .builder(CallbackWorkflow::class.java, workflowId)
            .requestContext(TestRequestContext.getCurrentRequestContext())
            .callbackHandler(callbackHandler)
            .build()

    @Test
    fun aFailedWorkflowReportsItsErrorOnce() {
        val thrown = assertThrows<NonRetryableError> { workflow().fail() }
        assertThat(thrown.message).contains("payment declined")
        runtime.awaitQuiet(workflowId)

        assertThat(runtime.status(workflowId)).isEqualTo(WorkflowInstance.Status.ERROR)
        assertThat(handler.callbacks()).containsExactly("onNonRetryableError")
        val call = handler.calls().single()
        assertThat(call.workflowId).isEqualTo(workflowId)
        assertThat(call.error).isInstanceOf(NonRetryableError::class.java)
        assertThat(call.error!!.message).contains("payment declined")
        assertThat(journal.all()).containsExactly("fail")
    }

    @Test
    fun aWorkflowThatParksInAWaitReportsWaitingOnce() {
        val thrown = assertThrows<CompletionException> { workflow().park().join() }
        assertThat(thrown.cause).isInstanceOf(WaitSignal::class.java)
        runtime.awaitQuiet(workflowId)

        assertThat(runtime.status(workflowId)).isEqualTo(WorkflowInstance.Status.WAITING)
        assertThat(handler.callbacks()).containsExactly("onWorkflowInWaitingStatus")
        assertThat(handler.calls().single().workflowId).isEqualTo(workflowId)
    }

    @Test
    fun anActionThatFailsWithARetryableErrorReportsItBeforeTheRetrySucceeds() {
        // The caller's call spans the retry and returns the result of the second attempt.
        assertThat(workflow().failOnceThenSucceed()).isEqualTo("second time lucky")
        runtime.awaitQuiet(workflowId)

        assertThat(runtime.status(workflowId)).isEqualTo(WorkflowInstance.Status.COMPLETED)
        assertThat(handler.callbacks()).containsExactly("onRetryableError", "onSuccess")
        val retryable = handler.calls().first()
        assertThat(retryable.error).isInstanceOf(RetryableError::class.java)
        assertThat(retryable.error!!.message).contains("try again")
        assertThat(journal.count("failOnceThenSucceed")).isEqualTo(2)
    }

    @Test
    fun onSuccessThatThrowsIsRetriedAndTheWorkflowStaysCompleted() {
        handler.failNext("onSuccess")

        // The caller still gets the result: the workflow is done, only the notification failed.
        assertThat(workflow().succeed()).isEqualTo("done")
        runtime.helper(workflowId).waitForCondition { handler.count("onSuccess") == 2 }
        runtime.awaitQuiet(workflowId)

        assertThat(handler.callbacks()).containsExactly("onSuccess", "onSuccess")
        val stored = runtime.store.getWorkflow(workflowId).get()
        assertThat(stored.status).isEqualTo(WorkflowInstance.Status.COMPLETED)
        assertThat(stored.flattenResult()!!.ok).isEqualTo("done")
        // Retrying the notification does not run the workflow's actions again.
        assertThat(journal.all()).containsExactly("succeed")
        assertThat(runtime.scheduler.getTask<Any>(workflowId).isEmpty).isTrue()
    }

    @Test
    fun onNonRetryableErrorThatThrowsIsRetriedAndTheWorkflowStaysFailed() {
        handler.failNext("onNonRetryableError")

        assertThrows<NonRetryableError> { workflow().fail() }
        runtime.helper(workflowId).waitForCondition { handler.count("onNonRetryableError") == 2 }
        runtime.awaitQuiet(workflowId)

        assertThat(handler.callbacks()).containsExactly("onNonRetryableError", "onNonRetryableError")
        // The retried call carries the same error as the first one.
        assertThat(handler.calls().last().error!!.message).contains("payment declined")
        val stored = runtime.store.getWorkflow(workflowId).get()
        assertThat(stored.status).isEqualTo(WorkflowInstance.Status.ERROR)
        assertThat(stored.flattenResult()!!.error!!.message).contains("payment declined")
        assertThat(journal.all()).containsExactly("fail")
        assertThat(runtime.scheduler.getTask<Any>(workflowId).isEmpty).isTrue()
    }

    @Test
    fun exhaustedPersistentRetriesAreReportedOnceToAHandlerThatImplementsTheCallback() {
        val thrown = assertThrows<RetriesExhaustedError> { workflow().exhaustRetries() }
        assertThat(thrown.message).contains("still unavailable")
        runtime.awaitQuiet(workflowId)

        assertThat(runtime.status(workflowId)).isEqualTo(WorkflowInstance.Status.RETRIES_EXHAUSTED)
        assertThat(handler.count("onRetriesExhausted")).isEqualTo(1)
        val call = handler.calls().single { it.callback == "onRetriesExhausted" }
        assertThat(call.error!!.message).contains("still unavailable")
        // One first attempt plus the one retry the strategy allows.
        assertThat(journal.count("alwaysUnavailable")).isEqualTo(2)
        assertThat(runtime.scheduler.getTask<Any>(workflowId).isEmpty).isTrue()
    }

    /**
     * Waits until the workflow task is either gone or has been given up on, which are the two ways
     * the scheduler can stop working on a workflow.
     */
    private fun awaitTaskGoneOrGivenUpOn() {
        runtime.helper(workflowId).waitForCondition {
            val task = runtime.scheduler.getTask<Any>(workflowId)
            (task.isEmpty || task.get().status == Task.Status.FAILED) && runtime.deps.schedulerExecutionQueue.admittedCount == 0
        }
    }

    @Test
    fun exhaustedRetriesWithAHandlerThatDoesNotImplementTheCallbackStillParkTheWorkflow() {
        // BasicRecordingCallbackHandler leaves onRetriesExhausted at the interface default, which
        // throws UnsupportedOperationException.
        val thrown =
            assertThrows<RetriesExhaustedError> {
                workflow(BasicRecordingCallbackHandler::class.java).exhaustRetries()
            }
        assertThat(thrown.message).contains("still unavailable")
        awaitTaskGoneOrGivenUpOn()

        // The callback failing does not change the outcome the caller and the store see.
        assertThat(runtime.status(workflowId)).isEqualTo(WorkflowInstance.Status.RETRIES_EXHAUSTED)
        assertThat(basicHandler.callbacks()).doesNotContain("onSuccess", "onNonRetryableError")
    }

    @Disabled(
        "Suspected engine bug: a throwing onRetriesExhausted (the interface default) reruns the workflow, so the " +
            "exhausted action runs again on every notification retry until the task is dead-lettered",
    )
    @Test
    fun aThrowingOnRetriesExhaustedDoesNotRunTheExhaustedActionAgain() {
        assertThrows<RetriesExhaustedError> {
            workflow(BasicRecordingCallbackHandler::class.java).exhaustRetries()
        }
        awaitTaskGoneOrGivenUpOn()

        // One first attempt plus the one retry the strategy allows, and nothing more: a failed
        // notification must not spend more attempts on an action whose retries are exhausted.
        assertThat(journal.count("alwaysUnavailable")).isEqualTo(2)
        // The workflow is parked for a manual retry, so no task should be left behind as failed.
        assertThat(runtime.scheduler.getFailedTasks<Any>()).isEmpty()
        assertThat(runtime.status(workflowId)).isEqualTo(WorkflowInstance.Status.RETRIES_EXHAUSTED)
    }
}
