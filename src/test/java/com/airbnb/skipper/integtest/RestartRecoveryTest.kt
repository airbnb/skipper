package com.airbnb.skipper.integtest

import com.airbnb.skipper.Actions
import com.airbnb.skipper.Execute
import com.airbnb.skipper.FixedRetryStrategy
import com.airbnb.skipper.RetryableError
import com.airbnb.skipper.SignalMethod
import com.airbnb.skipper.SkipperConfig
import com.airbnb.skipper.StateField
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.WorkflowMethod
import com.airbnb.skipper.internal.scheduler.Task
import com.airbnb.skipper.testutils.MutableClock
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

/**
 * A workflow that is parked when its runtime shuts down is picked up by the runtime that starts next
 * on the same database, as after a deploy or a restart.
 *
 * Runtime A takes each workflow as far as it can go for now (waiting for a signal or a timer, or
 * waiting to retry a failed step) and is then stopped with `stop()`. Runtime B is built afterwards
 * on the same database file and has to finish the workflow from what A left in the database.
 *
 * Both runtimes read one clock that follows real time and that the test can move ahead, standing in
 * for the hour that would otherwise have to pass before a timer or a retry is due.
 */
@Execution(ExecutionMode.SAME_THREAD)
class RestartRecoveryTest {
    @TempDir
    lateinit var directory: Path

    private val clock = MutableClock(Clock.systemUTC())
    private lateinit var runtimes: SharedDatabaseRuntimes
    private lateinit var a: SharedRuntime
    private lateinit var workflowId: String
    private lateinit var stepsRanOn: MutableList<String>

    @BeforeEach
    fun setUp() {
        runtimes = SharedDatabaseRuntimes(directory)
        a = runtimes.runtime("A", customize = ::useTestClock)
        workflowId = "request-${UUID.randomUUID()}"
        stepsRanOn = CopyOnWriteArrayList<String>().also { ranOn[workflowId] = it }
    }

    @AfterEach
    fun tearDown() {
        runtimes.shutDown()
        ranOn.remove(workflowId)
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aWaitingWorkflowIsCompletedByASignalSentThroughTheRuntimeThatReplacedItsOwn() {
        val b = runUntilWaitingThenReplaceAWithB()

        b.workflowFactory(ApprovalWorkflow::class.java, workflowId).approve("reviewer")

        val finished = b.helper(workflowId).waitForWorkflowToReachStatus(WorkflowInstance.Status.COMPLETED)
        assertEquals("approved by reviewer", resultOf(finished))
        // The step before the wait was saved by A and is not repeated; the one after it runs on B.
        assertEquals(listOf("request on A", "record on B"), stepsRanOn)
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aWaitingWorkflowTakesItsTimeoutBranchWhenItsTimerExpiresOnTheRuntimeThatReplacedItsOwn() {
        val b = runUntilWaitingThenReplaceAWithB()
        assertEquals(0, b.scheduler.countBacklog(), "the timer is not due yet, so B has nothing to run")

        clock.fastForward(APPROVAL_WINDOW.plusMinutes(1))

        val finished = b.helper(workflowId).waitForWorkflowToReachStatus(WorkflowInstance.Status.COMPLETED)
        assertEquals("nobody approved in time", resultOf(finished))
        assertEquals(listOf("request on A", "record on B"), stepsRanOn)
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aWorkflowWaitingToRetryAFailedStepIsRetriedByTheRuntimeThatReplacedItsOwn() {
        a.startScheduler()
        a.start(FlakyWorkflow::class.java, "run", workflowId)
        // The failure is recorded, and A has let go of the task: it is pending again, due when the
        // retry delay has passed.
        a.helper(workflowId).waitForCondition {
            a.store.getWorkflow(workflowId).exists { it.status == WorkflowInstance.Status.TRANSIENT_ERROR } &&
                a.scheduler.getTask<Any>(workflowId).exists { it.status == Task.Status.PENDING }
        }
        a.manager.stop()

        val b = runtimes.runtime("B", customize = ::useTestClock)
        b.startScheduler()
        assertEquals(0, b.scheduler.countBacklog(), "the retry is not due yet, so B has nothing to run")
        assertEquals(listOf("call on A"), stepsRanOn)

        clock.fastForward(RETRY_DELAY.plusMinutes(1))

        val finished = b.helper(workflowId).waitForWorkflowToReachStatus(WorkflowInstance.Status.COMPLETED)
        assertEquals("answered on B", resultOf(finished))
        assertEquals(listOf("call on A", "call on B"), stepsRanOn)
    }

    /** Runs the approval workflow on A until it waits, stops A, and returns a started runtime B. */
    private fun runUntilWaitingThenReplaceAWithB(): SharedRuntime {
        a.startScheduler()
        a.start(ApprovalWorkflow::class.java, "run", workflowId, inMemory = true)
        a.helper(workflowId).expectWorkflowToWait()
        a.manager.stop()

        val b = runtimes.runtime("B", customize = ::useTestClock)
        b.startScheduler()
        assertEquals(WorkflowInstance.Status.WAITING, b.statusOf(workflowId))
        return b
    }

    private fun useTestClock(config: SkipperConfig) {
        config.utcClock = clock
    }

    open class ApprovalWorkflow : Workflow() {
        private val steps = actions(RecordingSteps::class.java)

        @StateField var approvedBy: String? = null

        @WorkflowMethod
        open fun run(id: String): String {
            steps.request(id)
            val approved = waitUntil({ approvedBy != null }, APPROVAL_WINDOW)
            steps.record(id)
            return if (approved) "approved by $approvedBy" else "nobody approved in time"
        }

        @SignalMethod
        open fun approve(who: String) {
            approvedBy = who
        }
    }

    open class FlakyWorkflow : Workflow() {
        private val steps = actions(RecordingSteps::class.java)

        @WorkflowMethod
        open fun run(id: String): String = steps.callFlakyService(id)
    }

    open class RecordingSteps : Actions() {
        @Inject
        private lateinit var runtimeName: RuntimeName

        val retryInAnHour = FixedRetryStrategy(RETRY_DELAY, 5)

        @Execute
        open fun request(id: String): String = note(id, "request")

        @Execute
        open fun record(id: String): String = note(id, "record")

        /** Fails the first time it is called for a workflow and answers from then on. */
        @Execute(retryStrategy = "retryInAnHour")
        open fun callFlakyService(id: String): String {
            note(id, "call")
            if (ranOn.getValue(id).size == 1) {
                throw RetryableError("the service is unavailable")
            }
            return "answered on ${runtimeName.value}"
        }

        private fun note(
            id: String,
            step: String,
        ): String = "$step on ${runtimeName.value}".also { ranOn.getValue(id).add(it) }
    }

    private companion object {
        val APPROVAL_WINDOW: Duration = Duration.ofHours(1)
        val RETRY_DELAY: Duration = Duration.ofHours(1)

        /** The steps each workflow ran and on which runtime, in order, keyed by workflow id. */
        val ranOn = ConcurrentHashMap<String, MutableList<String>>()
    }
}
