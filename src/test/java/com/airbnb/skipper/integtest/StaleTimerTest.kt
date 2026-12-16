package com.airbnb.skipper.integtest

import com.airbnb.skipper.Actions
import com.airbnb.skipper.Execute
import com.airbnb.skipper.SignalMethod
import com.airbnb.skipper.SkipperError
import com.airbnb.skipper.StateField
import com.airbnb.skipper.Timer
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowCallbackHandler
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.WorkflowMethod
import com.airbnb.skipper.api.WorkflowInstanceView
import com.airbnb.skipper.testutils.MutableClock
import java.time.Clock
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

/**
 * A timed wait leaves a timer task in the scheduler, and that task comes due whether or not the
 * workflow still cares. These tests let it come due at awkward moments: after a signal already
 * satisfied the wait, after the workflow finished, and while the workflow is busy in an action.
 *
 * The clock follows real time and is moved forward by hand to reach a deadline.
 */
@Execution(ExecutionMode.SAME_THREAD)
class StaleTimerTest {
    private val clock = MutableClock(Clock.systemUTC())
    private lateinit var runtime: EndToEndRuntime

    @BeforeEach
    fun setUp() {
        Steps.reset()
        Callbacks.calls.clear()
        runtime =
            EndToEndRuntime {
                it.clock = clock
                // Longer than the deadline the busy-workflow test jumps past, so that jump does not
                // also make the running task's lease look expired.
                it.config.schedulerTaskLeaseDuration = Duration.ofMinutes(2)
            }
    }

    @AfterEach
    fun tearDown() {
        Steps.finishSlowStep.countDown()
        runtime.close()
    }

    private fun deadlineTimer(id: String): Timer = runtime.store.getTimer(id, DEADLINE_TIMER).get()

    private fun timerTaskIsGone(timer: Timer): Boolean = runtime.scheduler.getTask<Timer>(timer.getUniqueId()).isEmpty

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun theDeadlineOfAWaitASignalAlreadySatisfiedDoesNotDisturbAWorkflowWithStepsStillAhead() {
        val id = runtime.startAsync(ReviewWorkflow::class.java, input = true, callbackHandler = Callbacks::class.java)
        runtime.await(id, WorkflowInstance.Status.WAITING)
        val timer = deadlineTimer(id)
        assertEquals(Timer.Status.ACTIVE, timer.status)
        val workflow = runtime.factory(ReviewWorkflow::class.java, id)

        workflow.approve()
        runtime.awaitCondition { Steps.recorded.size == 1 }
        val beforeDeadline = runtime.await(id, WorkflowInstance.Status.WAITING)
        assertEquals(listOf("approved in time"), Steps.recorded.toList())
        assertEquals(Timer.Status.CANCELLED, deadlineTimer(id).status)
        val callbacksBeforeDeadline = Callbacks.calls.toList()

        // The original deadline comes due. Wait for its task to be dealt with before looking.
        assertFalse(timerTaskIsGone(timer), "the deadline's task is still in the scheduler, waiting to come due")
        clock.fastForward(DEADLINE.plusMinutes(1))
        runtime.awaitCondition { timerTaskIsGone(timer) }

        val afterDeadline = runtime.stored(id)
        assertEquals(WorkflowInstance.Status.WAITING, afterDeadline.status)
        assertEquals(beforeDeadline.version, afterDeadline.version, "the stale deadline must not write the instance")
        assertFalse(runtime.scheduler.getTask<Any>(id).isDefined, "the stale deadline must not schedule a run")
        assertEquals(Timer.Status.CANCELLED, deadlineTimer(id).status)
        assertEquals(listOf("approved in time"), Steps.recorded.toList(), "no action ran again")
        assertEquals(callbacksBeforeDeadline, Callbacks.calls.toList(), "no callback fired")

        // The workflow still finishes the normal way, remembering that the approval was in time.
        workflow.ship()
        runtime.await(id, WorkflowInstance.Status.COMPLETED)
        assertEquals("approved in time, shipped", runtime.storedResult(id))
        assertEquals(listOf("approved in time"), Steps.recorded.toList())
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun theDeadlineOfAWaitASignalAlreadySatisfiedDoesNotDisturbACompletedWorkflow() {
        val id = runtime.startAsync(ReviewWorkflow::class.java, input = false, callbackHandler = Callbacks::class.java)
        runtime.await(id, WorkflowInstance.Status.WAITING)
        val timer = deadlineTimer(id)

        runtime.factory(ReviewWorkflow::class.java, id).approve()
        val completed = runtime.await(id, WorkflowInstance.Status.COMPLETED)
        runtime.awaitCondition { Callbacks.calls.contains("onSuccess") }
        assertEquals("approved in time", runtime.storedResult(id))
        val callbacksBeforeDeadline = Callbacks.calls.toList()

        assertFalse(timerTaskIsGone(timer), "the deadline's task is still in the scheduler, waiting to come due")
        clock.fastForward(DEADLINE.plusMinutes(1))
        runtime.awaitCondition { timerTaskIsGone(timer) }

        val afterDeadline = runtime.stored(id)
        assertEquals(WorkflowInstance.Status.COMPLETED, afterDeadline.status)
        assertEquals(completed.version, afterDeadline.version, "the stale deadline must not write the instance")
        assertFalse(runtime.scheduler.getTask<Any>(id).isDefined, "the stale deadline must not schedule a run")
        assertEquals("approved in time", runtime.storedResult(id))
        assertEquals(Timer.Status.CANCELLED, deadlineTimer(id).status)
        assertEquals(listOf("approved in time"), Steps.recorded.toList(), "no action ran again")
        assertEquals(callbacksBeforeDeadline, Callbacks.calls.toList(), "no callback fired a second time")
        assertEquals(1, Callbacks.calls.count { it == "onSuccess" })
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aDeadlineThatComesDueWhileTheWorkflowIsBusyIsSeenOnceTheWorkflowIsFree() {
        val id = runtime.startAsync(ReminderWorkflow::class.java)
        runtime.await(id, WorkflowInstance.Status.WAITING)
        val timer = deadlineTimer(id)

        // A nudge wakes the workflow into a slow step, which the test holds open. The workflow's
        // task is leased for as long as that step runs.
        runtime.factory(ReminderWorkflow::class.java, id).nudge()
        assertTrue(Steps.slowStepStarted.await(60, TimeUnit.SECONDS), "the slow step never started")

        // The deadline passes meanwhile. The timer task has to back off rather than expire the
        // timer under a running workflow, so wait until it has been put back for later.
        clock.fastForward(BUSY_DEADLINE.plusSeconds(5))
        runtime.awaitCondition {
            runtime.scheduler.getTask<Timer>(timer.getUniqueId()).map { it.runAfter.isAfter(timer.expiresAt) }.getOrElse(false)
        }
        assertEquals(Timer.Status.ACTIVE, deadlineTimer(id).status, "the timer is not expired under a running workflow")
        assertEquals(WorkflowInstance.Status.RUNNING, runtime.stored(id).status)
        assertEquals(1, Steps.slowStepRuns.get())

        // Once the step is done the workflow parks on the same wait again, and the postponed
        // expiry then reaches it.
        Steps.finishSlowStep.countDown()
        clock.fastForward(Duration.ofSeconds(10))
        runtime.await(id, WorkflowInstance.Status.COMPLETED)
        assertEquals("no answer before the deadline", runtime.storedResult(id))
        assertEquals(Timer.Status.EXPIRED, deadlineTimer(id).status)
        assertEquals(1, Steps.slowStepRuns.get(), "the slow step ran once")
        runtime.awaitCondition { timerTaskIsGone(timer) }
    }

    /**
     * Waits up to [DEADLINE] for an approval and records how that went. Started with `true` it
     * then waits to be shipped, so it still has a step ahead of it after the approval.
     */
    open class ReviewWorkflow : Workflow() {
        private val steps = actions(Steps::class.java)

        @StateField var approved = false

        @StateField var shipped = false

        @WorkflowMethod
        open fun run(waitForShipping: Boolean): CompletableFuture<String> {
            val inTime = waitUntil({ approved }, DEADLINE, DEADLINE_TIMER)
            val outcome = steps.record(if (inTime) "approved in time" else "deadline passed")
            if (!waitForShipping) {
                return CompletableFuture.completedFuture(outcome)
            }
            waitUntil { shipped }
            return CompletableFuture.completedFuture("$outcome, shipped")
        }

        @SignalMethod
        open fun approve() {
            approved = true
        }

        @SignalMethod
        open fun ship() {
            shipped = true
        }
    }

    /**
     * Waits up to [BUSY_DEADLINE] for an answer. Every nudge it gets in the meantime makes its next
     * run do a slow step before it goes back to waiting.
     */
    open class ReminderWorkflow : Workflow() {
        private val steps = actions(Steps::class.java)

        @StateField var nudges = 0

        @StateField var answered = false

        @WorkflowMethod
        open fun run(): CompletableFuture<String> {
            if (nudges > 0) {
                steps.slowStep()
            }
            val inTime = waitUntil({ answered }, BUSY_DEADLINE, DEADLINE_TIMER)
            return CompletableFuture.completedFuture(if (inTime) "answered" else "no answer before the deadline")
        }

        @SignalMethod
        open fun nudge() {
            nudges++
        }
    }

    open class Steps : Actions() {
        @Execute
        open fun record(outcome: String): String {
            recorded.add(outcome)
            return outcome
        }

        @Execute
        open fun slowStep(): String {
            slowStepRuns.incrementAndGet()
            slowStepStarted.countDown()
            check(finishSlowStep.await(90, TimeUnit.SECONDS)) { "test never let the slow step finish" }
            return "done"
        }

        companion object {
            val recorded = ConcurrentLinkedQueue<String>()
            val slowStepRuns = AtomicInteger()

            @Volatile var slowStepStarted = CountDownLatch(1)

            @Volatile var finishSlowStep = CountDownLatch(1)

            fun reset() {
                recorded.clear()
                slowStepRuns.set(0)
                slowStepStarted = CountDownLatch(1)
                finishSlowStep = CountDownLatch(1)
            }
        }
    }

    /** Notes every callback the engine makes, by name. */
    open class Callbacks : WorkflowCallbackHandler {
        override fun onSuccess(workflowInstance: WorkflowInstanceView) {
            calls.add("onSuccess")
        }

        override fun onNonRetryableError(
            workflowInstance: WorkflowInstanceView,
            error: Throwable?,
        ) {
            calls.add("onNonRetryableError")
        }

        override fun onWorkflowInWaitingStatus(workflowInstance: WorkflowInstanceView) {
            calls.add("onWorkflowInWaitingStatus")
        }

        override fun onWorkflowTimeout(workflowInstance: WorkflowInstanceView) {
            calls.add("onWorkflowTimeout")
        }

        override fun onRetriesExhausted(
            workflowInstance: WorkflowInstanceView,
            lastError: Throwable?,
        ) {
            calls.add("onRetriesExhausted")
        }

        override fun onRetryableError(
            workflowInstance: WorkflowInstanceView,
            error: Throwable?,
        ) {
            calls.add("onRetryableError")
        }

        override fun onCompensationCompleted(workflowInstance: WorkflowInstanceView) {
            calls.add("onCompensationCompleted")
        }

        override fun onCompensationError(
            workflowInstance: WorkflowInstanceView,
            error: SkipperError?,
        ) {
            calls.add("onCompensationError")
        }

        override fun onCancelled(
            workflowInstance: WorkflowInstanceView,
            reason: String?,
        ) {
            calls.add("onCancelled")
        }

        companion object {
            val calls = ConcurrentLinkedQueue<String>()
        }
    }

    private companion object {
        const val DEADLINE_TIMER = "deadline"
        val DEADLINE: Duration = Duration.ofHours(1)
        val BUSY_DEADLINE: Duration = Duration.ofSeconds(30)
    }
}
