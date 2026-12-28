package com.airbnb.skipper.integtest

import com.airbnb.skipper.Actions
import com.airbnb.skipper.CancelledWorkflow
import com.airbnb.skipper.Compensate
import com.airbnb.skipper.Execute
import com.airbnb.skipper.FeatureGate
import com.airbnb.skipper.FixedRetryStrategy
import com.airbnb.skipper.NonRetryableError
import com.airbnb.skipper.RetryableError
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.WorkflowMethod
import com.airbnb.skipper.api.WorkflowInstanceStatusView
import com.airbnb.skipper.internal.api.WaitSignal
import com.airbnb.skipper.testutils.TestRequestContext
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

/**
 * Cancelling a workflow on a real runtime with the default feature gates, where a cancel is only
 * noticed at the next scheduling boundary, plus one mix of the in-flight cancellation gates.
 */
@Execution(ExecutionMode.SAME_THREAD)
@Timeout(value = 2, unit = TimeUnit.MINUTES)
class DefaultGateCancellationTest {
    /** The points where a test holds an action or a compensation in the middle of its run. */
    class Gates {
        val heldAction = Gate()
        val compensation = Gate()
    }

    open class CancellableWorkflow : Workflow() {
        private val actions = actions(CancellableActions::class.java)

        @WorkflowMethod(returnType = String::class)
        open fun stepThenWait(): CompletableFuture<String> {
            actions.first()
            waitUntil({ false }, Duration.ofHours(1))
            actions.afterWait()
            return CompletableFuture.completedFuture("finished")
        }

        @WorkflowMethod
        open fun threeSteps(): String {
            actions.held()
            actions.second()
            actions.third()
            return "finished"
        }

        @WorkflowMethod
        open fun oneStep(): String = actions.first()

        @WorkflowMethod
        open fun reserveThenFail(): String {
            actions.reserve("seat 12A")
            return actions.fail()
        }
    }

    open class CancellableActions : Actions() {
        @Inject
        private lateinit var journal: Journal

        @Inject
        private lateinit var gates: Gates

        @Execute
        open fun first(): String {
            journal.add("first")
            return "first done"
        }

        @Execute
        open fun afterWait(): String {
            journal.add("afterWait")
            return "afterWait done"
        }

        @Execute
        open fun held(): String {
            journal.add("held")
            gates.heldAction.pass()
            return "held done"
        }

        @Execute
        open fun second(): String {
            journal.add("second")
            return "second done"
        }

        @Execute
        open fun third(): String {
            journal.add("third")
            return "third done"
        }

        @Execute
        open fun reserve(seat: String): String {
            journal.add("reserve")
            return "reserved $seat"
        }

        /** Fails once so the workflow is left compensating, then waits for the test on the retry. */
        @Compensate(forExecute = "reserve")
        open fun release(
            seat: String,
            reservation: String,
        ) {
            journal.add("release")
            if (journal.count("release") == 1) {
                throw RetryableError("seat map is busy")
            }
            gates.compensation.pass()
        }

        @Execute
        open fun fail(): String {
            journal.add("fail")
            throw NonRetryableError("card declined")
        }
    }

    private val journal = Journal()
    private val gates = Gates()
    private val handler = RecordingCallbackHandler()
    private lateinit var runtime: EndToEndRuntime
    private val workflowId = UUID.randomUUID().toString()

    private fun start(gateOverrides: Map<FeatureGate.Keys, Boolean> = emptyMap()) {
        runtime =
            EndToEndRuntime(gateOverrides) { deps ->
                deps.addBinding(Journal::class.java, journal)
                deps.addBinding(Gates::class.java, gates)
                deps.addBinding(RecordingCallbackHandler::class.java, handler)
                deps.config.compensationRetryStrategy = FixedRetryStrategy(Duration.ZERO, 5)
            }
        runtime.start()
    }

    @AfterEach
    fun tearDown() {
        // Let a held action or compensation go, so no thread is left blocked after the test.
        gates.heldAction.open()
        gates.compensation.open()
        if (::runtime.isInitialized) runtime.stop()
    }

    private fun workflow(id: String = workflowId): CancellableWorkflow =
        runtime.workflowFactory
            .builder(CancellableWorkflow::class.java, id)
            .requestContext(TestRequestContext.getCurrentRequestContext())
            .callbackHandler(RecordingCallbackHandler::class.java)
            .build()

    private fun storedCancellationReason(): String? {
        val result = runtime.store.getWorkflow(workflowId).get().flattenResult()!!
        assertThat(result.error).isInstanceOf(CancelledWorkflow::class.java)
        return result.error!!.message
    }

    private fun parkInWait(): CancellableWorkflow {
        val workflow = workflow()
        val thrown = assertThrows<CompletionException> { workflow.stepThenWait().join() }
        assertThat(thrown.cause).isInstanceOf(WaitSignal::class.java)
        runtime.helper(workflowId).waitForWorkflowToReachStatus(WorkflowInstance.Status.WAITING)
        return workflow
    }

    @Test
    fun cancellingAWaitingWorkflowIsFinalEvenWhenItsTimerLaterComesDue() {
        start()
        val workflow = parkInWait()
        val timerTaskId = runtime.store.getTimers(workflowId).single().getUniqueId()
        assertThat(runtime.scheduler.getTask<Any>(timerTaskId).isDefined).isTrue()

        val cancelled = workflow.cancelWorkflowInstance("customer changed their mind")

        assertThat(cancelled.status).isEqualTo(WorkflowInstanceStatusView.CANCELLED)
        assertThat(runtime.status(workflowId)).isEqualTo(WorkflowInstance.Status.CANCELLED)
        assertThat(storedCancellationReason()).isEqualTo("customer changed their mind")
        assertThat(runtime.scheduler.getTask<Any>(workflowId).isEmpty).isTrue()
        assertThat(handler.callbacks()).containsExactly("onWorkflowInWaitingStatus", "onCancelled")
        assertThat(handler.calls().last().reason).isEqualTo("customer changed their mind")

        // The wait's timer comes due. It is handled, and the run it asks for finds a cancelled
        // workflow and does nothing.
        runtime.clock.fastForward(Duration.ofHours(2))
        runtime.helper(workflowId).waitForCondition { runtime.scheduler.getTask<Any>(timerTaskId).isEmpty }
        runtime.awaitQuiet(workflowId)

        assertThat(runtime.status(workflowId)).isEqualTo(WorkflowInstance.Status.CANCELLED)
        assertThat(storedCancellationReason()).isEqualTo("customer changed their mind")
        assertThat(journal.all()).containsExactly("first")
        assertThat(handler.callbacks()).containsExactly("onWorkflowInWaitingStatus", "onCancelled")
    }

    @Test
    fun cancellingWhileAnActionRunsLetsTheRunFinishButTheWorkflowStaysCancelled() {
        start()
        val workflow = workflow()
        val call = CompletableFuture.supplyAsync { workflow.threeSteps() }
        gates.heldAction.awaitReached()

        runtime.engine.cancelWorkflow(workflowId, "operator stopped it")
        assertThat(runtime.status(workflowId)).isEqualTo(WorkflowInstance.Status.CANCELLED)

        gates.heldAction.open()
        val thrown = assertThrows<ExecutionException> { call.get(30, TimeUnit.SECONDS) }
        runtime.awaitQuiet(workflowId)

        // The caller is told about the cancellation, not about the result the run computed.
        assertThat(thrown.cause).isInstanceOf(CancelledWorkflow::class.java)
        assertThat(thrown.cause!!.message).isEqualTo("operator stopped it")
        // With the default gates nothing checks for a cancel between actions, so the run that was
        // in flight carries on to the end, once. Its final write loses to the cancel, and nothing
        // runs the workflow again.
        assertThat(journal.all()).containsExactly("held", "second", "third")
        assertThat(runtime.status(workflowId)).isEqualTo(WorkflowInstance.Status.CANCELLED)
        assertThat(storedCancellationReason()).isEqualTo("operator stopped it")
        assertThat(runtime.scheduler.getTask<Any>(workflowId).isEmpty).isTrue()
        // The lost final write is reported to the handler as a retryable error, which is left out
        // here: what matters is one onCancelled and no onSuccess.
        assertThat(handler.callbacks().filter { it != "onRetryableError" }).containsExactly("onCancelled")
        assertThat(handler.calls().first { it.callback == "onCancelled" }.reason).isEqualTo("operator stopped it")
    }

    @Test
    fun cancellingMidFlightWithOnlyTheCheckpointsGateStopsBeforeTheNextAction() {
        start(mapOf(FeatureGate.Keys.INFLIGHT_CANCELLATION_CHECKPOINTS to true))
        val workflow = workflow()
        val call = CompletableFuture.supplyAsync { workflow.threeSteps() }
        gates.heldAction.awaitReached()

        runtime.engine.cancelWorkflow(workflowId, "operator stopped it")
        gates.heldAction.open()
        val thrown = assertThrows<ExecutionException> { call.get(30, TimeUnit.SECONDS) }
        runtime.awaitQuiet(workflowId)

        assertThat(thrown.cause).isInstanceOf(CancelledWorkflow::class.java)
        assertThat(thrown.cause!!.message).isEqualTo("operator stopped it")

        // The interrupt gate is off, so the running action is left to finish; the cancel is
        // noticed before the next action starts.
        assertThat(journal.all()).containsExactly("held")
        assertThat(runtime.status(workflowId)).isEqualTo(WorkflowInstance.Status.CANCELLED)
        assertThat(storedCancellationReason()).isEqualTo("operator stopped it")
        assertThat(runtime.scheduler.getTask<Any>(workflowId).isEmpty).isTrue()
        assertThat(handler.callbacks()).containsExactly("onCancelled")
    }

    @Test
    fun cancellingACompletedWorkflowIsRejected() {
        start()
        assertThat(workflow().oneStep()).isEqualTo("first done")
        runtime.awaitQuiet(workflowId)

        val thrown = assertThrows<IllegalArgumentException> { runtime.engine.cancelWorkflow(workflowId, "too late") }

        assertThat(thrown.message).contains("terminal state")
        assertThat(runtime.status(workflowId)).isEqualTo(WorkflowInstance.Status.COMPLETED)
        assertThat(handler.callbacks()).containsExactly("onSuccess")
    }

    @Test
    fun cancellingAnUnknownWorkflowIsRejected() {
        start()

        val thrown = assertThrows<IllegalArgumentException> { runtime.engine.cancelWorkflow("no-such-workflow", "whatever") }

        assertThat(thrown.message).contains("not found")
    }

    @Test
    fun cancellingTwiceIsRejectedTheSecondTime() {
        start()
        val workflow = parkInWait()
        workflow.cancelWorkflowInstance("first reason")

        val thrown = assertThrows<IllegalArgumentException> { workflow.cancelWorkflowInstance("second reason") }

        assertThat(thrown.message).contains("terminal state")
        assertThat(storedCancellationReason()).isEqualTo("first reason")
        assertThat(handler.count("onCancelled")).isEqualTo(1)
    }

    @Test
    fun cancellingAWorkflowThatIsCompensatingIsRejected() {
        start()
        assertThrows<NonRetryableError> { workflow().reserveThenFail() }
        // The first compensation attempt failed and the retry is now held mid-run.
        gates.compensation.awaitReached()
        assertThat(runtime.status(workflowId)).isEqualTo(WorkflowInstance.Status.COMPENSATION_IN_PROGRESS)

        val thrown = assertThrows<IllegalArgumentException> { runtime.engine.cancelWorkflow(workflowId, "stop compensating") }

        assertThat(thrown.message).contains("terminal state")
        gates.compensation.open()
        runtime.helper(workflowId).waitForWorkflowToReachStatus(WorkflowInstance.Status.COMPENSATION_COMPLETED)
        runtime.awaitQuiet(workflowId)
        assertThat(runtime.status(workflowId)).isEqualTo(WorkflowInstance.Status.COMPENSATION_COMPLETED)
        assertThat(journal.all()).containsExactly("reserve", "fail", "release", "release")
        assertThat(handler.callbacks()).doesNotContain("onCancelled")
        assertThat(handler.count("onCompensationCompleted")).isEqualTo(1)
    }
}
