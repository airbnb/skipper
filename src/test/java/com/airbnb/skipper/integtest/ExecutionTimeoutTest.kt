package com.airbnb.skipper.integtest

import com.airbnb.skipper.Actions
import com.airbnb.skipper.ComponentFactory
import com.airbnb.skipper.Execute
import com.airbnb.skipper.ExecutionTimeout
import com.airbnb.skipper.FixedRetryStrategy
import com.airbnb.skipper.RetryableError
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.WorkflowMethod
import com.airbnb.skipper.WorkflowOptions
import com.airbnb.skipper.internal.api.WaitSignal
import com.airbnb.skipper.internal.scheduler.ScheduleRequest
import com.airbnb.skipper.internal.scheduler.Scheduler
import com.airbnb.skipper.internal.scheduler.Task
import com.airbnb.skipper.internal.scheduler.sqlite.SqliteScheduler
import com.airbnb.skipper.testutils.MutableClock
import com.airbnb.skipper.testutils.TestRequestContext
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

/**
 * Execution timeouts on a real runtime with the default feature gates. The timeout is always
 * passed per invocation; the runtime itself is configured with none.
 */
@Execution(ExecutionMode.SAME_THREAD)
@Timeout(value = 2, unit = TimeUnit.MINUTES)
class ExecutionTimeoutTest {
    open class TimedWorkflow : Workflow() {
        private val actions = actions(TimedActions::class.java)

        @WorkflowMethod(returnType = String::class)
        open fun waitForever(): CompletableFuture<String> {
            waitUntil { false }
            return CompletableFuture.completedFuture("resumed")
        }

        @WorkflowMethod(returnType = String::class)
        open fun waitTenMinutesThenAct(): CompletableFuture<String> {
            waitUntil({ false }, Duration.ofMinutes(10))
            actions.afterWait()
            return CompletableFuture.completedFuture("finished")
        }

        @WorkflowMethod(returnType = String::class)
        open fun heldThenWait(): CompletableFuture<String> {
            actions.held()
            waitUntil({ false }, Duration.ofHours(1))
            actions.afterWait()
            return CompletableFuture.completedFuture("finished")
        }

        @WorkflowMethod
        open fun heldThenFinish(): String {
            actions.held()
            return actions.afterHeld()
        }

        @WorkflowMethod
        open fun retryInTenMinutes(): String = actions.unavailable()

        @WorkflowMethod
        open fun oneStep(): String = actions.afterHeld()
    }

    open class TimedActions : Actions() {
        @Inject
        private lateinit var journal: Journal

        @Inject
        private lateinit var gate: Gate

        val retryInTenMinutes = FixedRetryStrategy(Duration.ofMinutes(10), 5)

        @Execute
        open fun held(): String {
            journal.add("held")
            gate.pass()
            return "held done"
        }

        @Execute
        open fun afterHeld(): String {
            journal.add("afterHeld")
            return "afterHeld done"
        }

        @Execute
        open fun afterWait(): String {
            journal.add("afterWait")
            return "afterWait done"
        }

        @Execute(retryStrategy = "retryInTenMinutes")
        open fun unavailable(): String {
            journal.add("unavailable")
            throw RetryableError("service unavailable")
        }
    }

    /**
     * Moves the clock forward right after a workflow's first task is stored, as if the task then
     * sat in the queue for that long before a worker picked it up.
     */
    class QueueDelayScheduler(
        private val delegate: Scheduler,
        private val delay: Duration,
        private val clock: () -> MutableClock,
    ) : Scheduler by delegate {
        private val pending = AtomicBoolean(true)

        override fun <T> schedule(request: ScheduleRequest<T>): Task<T> {
            val task = delegate.schedule(request)
            if (request.type == Task.Type.WORKFLOW && pending.compareAndSet(true, false)) {
                clock().fastForward(delay)
            }
            return task
        }
    }

    private val journal = Journal()
    private val gate = Gate()
    private val handler = RecordingCallbackHandler()
    private lateinit var runtime: EndToEndRuntime
    private val workflowId = UUID.randomUUID().toString()

    private fun start(queueDelay: Duration? = null) {
        runtime =
            EndToEndRuntime { deps ->
                deps.addBinding(Journal::class.java, journal)
                deps.addBinding(Gate::class.java, gate)
                deps.addBinding(RecordingCallbackHandler::class.java, handler)
                if (queueDelay != null) {
                    deps.config.scheduler =
                        ComponentFactory { config ->
                            QueueDelayScheduler(SqliteScheduler.Factory().create(config), queueDelay) { runtime.clock }
                        }
                }
            }
        runtime.start()
    }

    @AfterEach
    fun tearDown() {
        gate.open()
        if (::runtime.isInitialized) runtime.stop()
    }

    private fun workflow(
        executionTimeout: Duration?,
        id: String = workflowId,
    ): TimedWorkflow {
        val builder =
            runtime.workflowFactory
                .builder(TimedWorkflow::class.java, id)
                .requestContext(TestRequestContext.getCurrentRequestContext())
                .callbackHandler(RecordingCallbackHandler::class.java)
        if (executionTimeout != null) {
            builder.workflowOptions(WorkflowOptions(executionTimeout = executionTimeout))
        }
        return builder.build()
    }

    private fun timeoutTask(id: String = workflowId) = runtime.scheduler.getTask<Any>("$id:timeout")

    private fun callbacksOf(id: String): List<String> = handler.calls().filter { it.workflowId == id }.map { it.callback }

    @Test
    fun aTimeoutThatComesDueWhileAnActionRunsTakesEffectAtTheNextRun() {
        start()
        val workflow = workflow(Duration.ofSeconds(2))
        val call = CompletableFuture.supplyAsync { workflow.heldThenWait().join() }
        gate.awaitReached()

        // The timeout comes due and is handled while the action is still running. Handling it only
        // asks for another run of the workflow; the run in flight is left alone.
        runtime.helper(workflowId).waitForCondition { timeoutTask().isEmpty }
        assertThat(runtime.status(workflowId)).isEqualTo(WorkflowInstance.Status.RUNNING)
        assertThat(handler.callbacks()).isEmpty()

        gate.open()
        // The run in flight carries on and parks the workflow in its wait, which is what the caller sees.
        val thrown = assertThrows<ExecutionException> { call.get(30, TimeUnit.SECONDS) }
        assertThat(thrown.cause).isInstanceOf(WaitSignal::class.java)

        // The run the timeout asked for then finds the workflow past its deadline.
        runtime.helper(workflowId).waitForWorkflowToReachStatus(WorkflowInstance.Status.TIMEOUT)
        runtime.awaitQuiet(workflowId)
        assertThat(runtime.status(workflowId)).isEqualTo(WorkflowInstance.Status.TIMEOUT)
        assertThat(handler.callbacks()).containsExactly("onWorkflowInWaitingStatus", "onWorkflowTimeout")
        assertThat(journal.all()).containsExactly("held")
    }

    @Test
    fun aRunThatFinishesTheWorkflowAfterItsTimeoutCameDueStillCompletesIt() {
        start()
        val workflow = workflow(Duration.ofSeconds(2))
        val call = CompletableFuture.supplyAsync { workflow.heldThenFinish() }
        gate.awaitReached()
        runtime.helper(workflowId).waitForCondition { timeoutTask().isEmpty }

        gate.open()

        // A timeout is only applied when a run starts, so a run that was already in flight and
        // reaches the end of the workflow completes it.
        assertThat(call.get(30, TimeUnit.SECONDS)).isEqualTo("afterHeld done")
        runtime.awaitQuiet(workflowId)
        val stored = runtime.store.getWorkflow(workflowId).get()
        assertThat(stored.status).isEqualTo(WorkflowInstance.Status.COMPLETED)
        assertThat(stored.flattenResult()!!.ok).isEqualTo("afterHeld done")
        assertThat(journal.all()).containsExactly("held", "afterHeld")
        assertThat(handler.callbacks()).contains("onSuccess").doesNotContain("onWorkflowTimeout")
    }

    @Test
    fun aWorkflowQueuedPastItsTimeoutFailsItsCallerWithExecutionTimeoutAndNeverRuns() {
        // Three seconds in the queue against a two second timeout, and well inside the ten second
        // task lease, so the task is not handed out a second time.
        start(queueDelay = Duration.ofSeconds(3))

        assertThrows<ExecutionTimeout> { workflow(Duration.ofSeconds(2)).oneStep() }

        // The timeout task itself comes due a little later and must not report the timeout again.
        runtime.helper(workflowId).waitForCondition { timeoutTask().isEmpty }
        runtime.awaitQuiet(workflowId)
        assertThat(runtime.status(workflowId)).isEqualTo(WorkflowInstance.Status.TIMEOUT)
        assertThat(handler.callbacks()).containsExactly("onWorkflowTimeout")
        assertThat(journal.all()).isEmpty()
    }

    @Test
    fun aTimeoutThatComesDueWhileWaitingForARetryStopsTheRetries() {
        start()
        val workflow = workflow(Duration.ofMinutes(1))
        val call = CompletableFuture.supplyAsync { workflow.retryInTenMinutes() }
        // The first attempt has failed and the workflow is idle until its retry in ten minutes.
        runtime.helper(workflowId).waitForCondition {
            runtime.store.getWorkflow(workflowId).exists { it.status == WorkflowInstance.Status.TRANSIENT_ERROR } &&
                runtime.deps.schedulerExecutionQueue.admittedCount == 0
        }
        assertThat(journal.all()).containsExactly("unavailable")

        // Past the one minute timeout, well before the retry.
        runtime.clock.fastForward(Duration.ofMinutes(2))
        runtime.helper(workflowId).waitForWorkflowToReachStatus(WorkflowInstance.Status.TIMEOUT)
        runtime.awaitQuiet(workflowId)
        // The caller never gets a result. Which error it sees depends on its own polling for the
        // retried run, so only the failure is asserted.
        assertThrows<ExecutionException> { call.get(30, TimeUnit.SECONDS) }

        assertThat(handler.callbacks()).containsExactly("onRetryableError", "onWorkflowTimeout")
        // Nothing is left to run the retry, even once its time has passed.
        assertThat(runtime.scheduler.getTask<Any>(workflowId).isEmpty).isTrue()
        runtime.clock.fastForward(Duration.ofMinutes(20))
        runtime.awaitQuiet(workflowId)
        assertThat(runtime.status(workflowId)).isEqualTo(WorkflowInstance.Status.TIMEOUT)
        assertThat(journal.all()).containsExactly("unavailable")
        assertThat(handler.callbacks()).containsExactly("onRetryableError", "onWorkflowTimeout")
    }

    @Test
    fun aTimeoutPassedWithTheInvocationIsHonoured() {
        start()
        val untimedId = UUID.randomUUID().toString()
        assertThrows<CompletionException> { workflow(Duration.ofMinutes(1)).waitForever().join() }
        assertThrows<CompletionException> { workflow(null, untimedId).waitForever().join() }
        runtime.helper(workflowId).waitForWorkflowToReachStatus(WorkflowInstance.Status.WAITING)
        runtime.helper(untimedId).waitForWorkflowToReachStatus(WorkflowInstance.Status.WAITING)

        // Only the invocation that asked for a timeout has one.
        val timed = runtime.store.getWorkflow(workflowId).get()
        assertThat(Duration.between(timed.createdAt, timed.timeoutTime)).isBetween(Duration.ofSeconds(59), Duration.ofSeconds(61))
        assertThat(timeoutTask().isDefined).isTrue()
        assertThat(runtime.store.getWorkflow(untimedId).get().timeoutTime).isNull()
        assertThat(timeoutTask(untimedId).isEmpty).isTrue()

        runtime.clock.fastForward(Duration.ofMinutes(2))
        runtime.helper(workflowId).waitForWorkflowToReachStatus(WorkflowInstance.Status.TIMEOUT)
        runtime.awaitQuiet(workflowId)

        assertThat(callbacksOf(workflowId)).containsExactly("onWorkflowInWaitingStatus", "onWorkflowTimeout")
        assertThat(runtime.status(untimedId)).isEqualTo(WorkflowInstance.Status.WAITING)
        assertThat(callbacksOf(untimedId)).containsExactly("onWorkflowInWaitingStatus")
    }

    @Test
    fun aTimedOutWorkflowStaysTimedOutWhenItsWaitTimerLaterComesDue() {
        start()
        assertThrows<CompletionException> { workflow(Duration.ofMinutes(1)).waitTenMinutesThenAct().join() }
        runtime.helper(workflowId).waitForWorkflowToReachStatus(WorkflowInstance.Status.WAITING)
        val timerTaskId = runtime.store.getTimers(workflowId).single().getUniqueId()

        runtime.clock.fastForward(Duration.ofMinutes(2))
        runtime.helper(workflowId).waitForWorkflowToReachStatus(WorkflowInstance.Status.TIMEOUT)
        runtime.awaitQuiet(workflowId)
        assertThat(handler.callbacks()).containsExactly("onWorkflowInWaitingStatus", "onWorkflowTimeout")
        assertThat(runtime.scheduler.getTask<Any>(timerTaskId).isDefined).isTrue()

        // The ten minute wait ends. Its timer is handled, and the run it asks for does nothing.
        runtime.clock.fastForward(Duration.ofMinutes(20))
        runtime.helper(workflowId).waitForCondition { runtime.scheduler.getTask<Any>(timerTaskId).isEmpty }
        runtime.awaitQuiet(workflowId)

        assertThat(runtime.status(workflowId)).isEqualTo(WorkflowInstance.Status.TIMEOUT)
        assertThat(journal.all()).isEmpty()
        assertThat(handler.callbacks()).containsExactly("onWorkflowInWaitingStatus", "onWorkflowTimeout")
    }
}
