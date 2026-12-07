package com.airbnb.skipper.integtest

import com.airbnb.skipper.Actions
import com.airbnb.skipper.Execute
import com.airbnb.skipper.SignalMethod
import com.airbnb.skipper.StateField
import com.airbnb.skipper.Timer
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.WorkflowMethod
import com.airbnb.skipper.testutils.MutableClock
import java.time.Clock
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

/**
 * `sleep`, and what happens when two waits are given the same timer id.
 *
 * The clock follows real time and is moved forward by hand to reach a deadline.
 */
@Execution(ExecutionMode.SAME_THREAD)
class SleepAndTimerReuseTest {
    private val clock = MutableClock(Clock.systemUTC())
    private lateinit var runtime: EndToEndRuntime

    @BeforeEach
    fun setUp() {
        Diary.entries.clear()
        runtime = EndToEndRuntime { it.clock = clock }
    }

    @AfterEach
    fun tearDown() {
        runtime.close()
    }

    private fun timers(id: String): Map<String, Timer> = runtime.store.getTimers(id).toJavaList().associateBy { it.id }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aSleepingWorkflowResumesOnlyAfterTheDurationAndEachSleepHasItsOwnTimer() {
        val id = runtime.startAsync(NapWorkflow::class.java)
        // A second workflow that sleeps for less. When it wakes, the scheduler has provably handled
        // everything due at that moment, so the longer sleeper is asleep by choice, not by delay.
        val shortSleeper = runtime.startAsync(ShortNapWorkflow::class.java)
        val asleep = runtime.await(id, WorkflowInstance.Status.WAITING)
        runtime.await(shortSleeper, WorkflowInstance.Status.WAITING)
        assertEquals(listOf("before the first nap"), Diary.entries.toList())
        val firstNap = timers(id).values.single()
        assertEquals(Timer.Status.ACTIVE, firstNap.status)
        assertEquals(FIRST_NAP, firstNap.duration)

        // One minute short of the first nap: the short sleeper wakes, the long one does not.
        clock.fastForward(FIRST_NAP.minusMinutes(1))
        runtime.await(shortSleeper, WorkflowInstance.Status.COMPLETED)
        val stillAsleep = runtime.stored(id)
        assertEquals(WorkflowInstance.Status.WAITING, stillAsleep.status)
        assertEquals(asleep.version, stillAsleep.version, "nothing ran the workflow before its nap was over")
        assertEquals(listOf("before the first nap"), Diary.entries.toList())
        assertEquals(Timer.Status.ACTIVE, timers(id).values.single().status)

        // Past the first nap: it carries on to the second one, which gets a timer of its own.
        clock.fastForward(Duration.ofMinutes(2))
        runtime.awaitCondition { timers(id).size == 2 }
        runtime.helper(id).waitForExecutionFlowToFinish()
        assertEquals(listOf("before the first nap", "between the naps"), Diary.entries.toList())
        assertEquals(WorkflowInstance.Status.WAITING, runtime.stored(id).status)
        val secondNap = timers(id).values.single { it.id != firstNap.id }
        assertEquals(Timer.Status.EXPIRED, timers(id).getValue(firstNap.id).status)
        assertEquals(Timer.Status.ACTIVE, secondNap.status)
        assertEquals(SECOND_NAP, secondNap.duration)

        clock.fastForward(SECOND_NAP.plusMinutes(1))
        runtime.await(id, WorkflowInstance.Status.COMPLETED)
        assertEquals("rested", runtime.storedResult(id))
        assertEquals(listOf("before the first nap", "between the naps", "after the second nap"), Diary.entries.toList())
        assertEquals(setOf(Timer.Status.EXPIRED), timers(id).values.map { it.status }.toSet())
        assertEquals(2, timers(id).size)
    }

    /**
     * A timer id names one wait. `waitUntil` asks the caller to keep ids unique and does not check.
     * This pins what two waits sharing an id do when the first one is satisfied:
     *
     * 1. In the run that satisfies the first wait, the second still sees the shared timer as
     *    running, so it parks the workflow without creating a timer of its own.
     * 2. That run stores the shared timer as cancelled, so the second wait has no deadline left:
     *    the original deadline passes and nothing happens.
     * 3. The next time anything wakes the workflow, the second wait finds the cancelled timer and
     *    reports success on the spot, without looking at its own condition.
     */
    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aSecondWaitReusingATimerIdOfASatisfiedWaitLosesItsDeadlineAndThenSucceedsOnAnyWakeUp() {
        val id = runtime.startAsync(ReusedTimerWorkflow::class.java)
        runtime.await(id, WorkflowInstance.Status.WAITING)
        val workflow = runtime.factory(ReusedTimerWorkflow::class.java, id)

        workflow.approve()
        val parked = runtime.await(id, WorkflowInstance.Status.WAITING)
        val timer = timers(id).values.single()
        assertEquals(SHARED_TIMER, timer.id)
        assertEquals(Timer.Status.CANCELLED, timer.status)

        clock.fastForward(SHARED_DEADLINE.plusMinutes(1))
        runtime.awaitCondition { runtime.scheduler.getTask<Timer>(timer.getUniqueId()).isEmpty }
        val afterDeadline = runtime.stored(id)
        assertEquals(WorkflowInstance.Status.WAITING, afterDeadline.status)
        assertEquals(parked.version, afterDeadline.version, "the second wait is not woken by the shared deadline")

        workflow.remind()
        runtime.await(id, WorkflowInstance.Status.COMPLETED)
        assertEquals("approved in time: true, paid in time: true, paid: false", runtime.storedResult(id))
        assertEquals(Timer.Status.CANCELLED, timers(id).values.single().status)
    }

    /**
     * The other half of the same rule: the first wait timed out, so the second reports a timeout
     * although its own condition already holds.
     */
    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aSecondWaitReusingATimerIdTakesOverTheTimeoutOfTheFirstEvenIfItsConditionHolds() {
        val id = runtime.startAsync(ReusedTimerWorkflow::class.java)
        runtime.await(id, WorkflowInstance.Status.WAITING)
        runtime.factory(ReusedTimerWorkflow::class.java, id).pay()
        runtime.await(id, WorkflowInstance.Status.WAITING)

        clock.fastForward(SHARED_DEADLINE.plusMinutes(1))

        runtime.await(id, WorkflowInstance.Status.COMPLETED)
        assertEquals("approved in time: false, paid in time: false, paid: true", runtime.storedResult(id))
        val timer = timers(id).values.single()
        assertEquals(SHARED_TIMER, timer.id)
        assertEquals(Timer.Status.EXPIRED, timer.status)
    }

    /** Naps twice, writing in the diary around each nap. */
    open class NapWorkflow : Workflow() {
        private val diary = actions(Diary::class.java)

        @WorkflowMethod
        open fun run(): CompletableFuture<String> {
            diary.write("before the first nap")
            sleep(FIRST_NAP)
            diary.write("between the naps")
            sleep(SECOND_NAP)
            diary.write("after the second nap")
            return CompletableFuture.completedFuture("rested")
        }
    }

    open class ShortNapWorkflow : Workflow() {
        @WorkflowMethod
        open fun run(): CompletableFuture<String> {
            sleep(FIRST_NAP.dividedBy(2))
            return CompletableFuture.completedFuture("awake")
        }
    }

    /** Two waits in a row that were, by mistake, given the same timer id. */
    open class ReusedTimerWorkflow : Workflow() {
        @StateField var approved = false

        @StateField var paid = false

        @StateField var reminders = 0

        @WorkflowMethod
        open fun run(): CompletableFuture<String> {
            val approvedInTime = waitUntil({ approved }, SHARED_DEADLINE, SHARED_TIMER)
            val paidInTime = waitUntil({ paid }, SHARED_DEADLINE, SHARED_TIMER)
            return CompletableFuture.completedFuture("approved in time: $approvedInTime, paid in time: $paidInTime, paid: $paid")
        }

        @SignalMethod
        open fun approve() {
            approved = true
        }

        @SignalMethod
        open fun pay() {
            paid = true
        }

        @SignalMethod
        open fun remind() {
            reminders++
        }
    }

    open class Diary : Actions() {
        @Execute
        open fun write(entry: String): String {
            entries.add(entry)
            return entry
        }

        companion object {
            val entries = ConcurrentLinkedQueue<String>()
        }
    }

    private companion object {
        val FIRST_NAP: Duration = Duration.ofMinutes(10)
        val SECOND_NAP: Duration = Duration.ofMinutes(20)
        val SHARED_DEADLINE: Duration = Duration.ofHours(1)
        const val SHARED_TIMER = "deadline"
    }
}
