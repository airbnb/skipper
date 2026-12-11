package com.airbnb.skipper.integtest

import com.airbnb.skipper.Actions
import com.airbnb.skipper.Compensate
import com.airbnb.skipper.Execute
import com.airbnb.skipper.FixedRetryStrategy
import com.airbnb.skipper.NonRetryableError
import com.airbnb.skipper.RetryableError
import com.airbnb.skipper.SignalMethod
import com.airbnb.skipper.StateField
import com.airbnb.skipper.TerminalWorkflowError
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.WorkflowMethod
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

/**
 * A signal can only reach a workflow that is still going. These tests send one to a workflow that
 * has finished, to one that is undoing its work, and to an id that was never started, and check
 * that the caller is told and that nothing stored changes.
 */
@Execution(ExecutionMode.SAME_THREAD)
class SignalRejectionTest {
    private lateinit var runtime: EndToEndRuntime

    @BeforeEach
    fun setUp() {
        BookingActions.reset()
        runtime =
            EndToEndRuntime {
                // The default waits 30 s before a compensation is tried again.
                it.config.compensationRetryStrategy = FixedRetryStrategy(Duration.ofMillis(100), 20)
            }
    }

    @AfterEach
    fun tearDown() {
        BookingActions.finishUndo.countDown()
        runtime.close()
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aSignalToACompletedWorkflowIsRejectedAndChangesNothing() {
        val id = runtime.startAsync(NoteWorkflow::class.java)
        runtime.await(id, WorkflowInstance.Status.WAITING)
        val workflow = runtime.factory(NoteWorkflow::class.java, id)
        workflow.note("first")
        val completed = runtime.await(id, WorkflowInstance.Status.COMPLETED)
        assertEquals("noted first", runtime.storedResult(id))

        val error = assertThrows(TerminalWorkflowError::class.java) { workflow.note("second") }
        assertTrue(error.message!!.contains(id), "the error names the workflow: ${error.message}")

        val after = runtime.stored(id)
        assertEquals(WorkflowInstance.Status.COMPLETED, after.status)
        assertEquals(completed.version, after.version, "a rejected signal does not write the instance")
        assertEquals("first", after.state.get("note").get())
        assertEquals("noted first", runtime.storedResult(id))
        assertFalse(runtime.scheduler.getTask<Any>(id).isDefined, "a rejected signal schedules no run")
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aSignalToACompensatingWorkflowIsRejectedAndCompensationStillFinishes() {
        val id = runtime.startAsync(BookingWorkflow::class.java)
        // The first undo attempt fails with a retryable error, which is what puts the instance in
        // COMPENSATION_IN_PROGRESS. The second attempt is then held open by the test.
        assertTrue(BookingActions.undoHeld.await(60, TimeUnit.SECONDS), "the second undo attempt never started")
        val compensating = runtime.stored(id)
        assertEquals(WorkflowInstance.Status.COMPENSATION_IN_PROGRESS, compensating.status)

        val workflow = runtime.factory(BookingWorkflow::class.java, id)
        assertThrows(TerminalWorkflowError::class.java) { workflow.note("too late") }

        val afterSignal = runtime.stored(id)
        assertEquals(WorkflowInstance.Status.COMPENSATION_IN_PROGRESS, afterSignal.status)
        assertEquals(compensating.version, afterSignal.version, "a rejected signal does not write the instance")
        assertTrue(afterSignal.state.get("note").map { it == null }.getOrElse(true), "the note was not stored")
        assertFalse(runtime.scheduler.getTask<Any>(id).isDefined, "a rejected signal schedules no workflow run")

        BookingActions.finishUndo.countDown()
        val done = runtime.await(id, WorkflowInstance.Status.COMPENSATION_COMPLETED)
        runtime.awaitCondition { runtime.scheduler.getTask<Any>("$id-compensation").isEmpty }
        assertEquals(2, BookingActions.undoAttempts.get(), "the undo ran once more after the failed attempt, and only once")
        assertTrue(done.state.get("note").map { it == null }.getOrElse(true))
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aSignalToAnUnknownWorkflowIdThrows() {
        val id = "never-started-${UUID.randomUUID()}"
        val workflow = runtime.factory(NoteWorkflow::class.java, id)

        val error = assertThrows(IllegalArgumentException::class.java) { workflow.note("anyone there?") }

        assertTrue(error.message!!.contains(id), "the error names the missing workflow: ${error.message}")
        assertTrue(runtime.store.getWorkflow(id).isEmpty, "sending a signal does not create the workflow")
        assertFalse(runtime.scheduler.getTask<Any>(id).isDefined)
    }

    /** Waits for a note, then finishes. */
    open class NoteWorkflow : Workflow() {
        @StateField var note: String? = null

        @WorkflowMethod
        open fun run(): CompletableFuture<String> {
            waitUntil { note != null }
            return CompletableFuture.completedFuture("noted $note")
        }

        @SignalMethod
        open fun note(text: String) {
            note = text
        }
    }

    /** Reserves a seat, then fails to charge for it, so the reservation has to be undone. */
    open class BookingWorkflow : Workflow() {
        private val actions = actions(BookingActions::class.java)

        @StateField var note: String? = null

        @WorkflowMethod
        open fun run(): CompletableFuture<String> {
            actions.reserve("seat 12A")
            actions.charge()
            return CompletableFuture.completedFuture("booked")
        }

        @SignalMethod
        open fun note(text: String) {
            note = text
        }
    }

    open class BookingActions : Actions() {
        @Execute
        open fun reserve(seat: String): String = "reserved $seat"

        @Compensate(forExecute = "reserve")
        open fun undoReserve(
            seat: String,
            reservation: String,
        ) {
            if (undoAttempts.incrementAndGet() == 1) {
                throw RetryableError("the reservation system is busy")
            }
            undoHeld.countDown()
            check(finishUndo.await(60, TimeUnit.SECONDS)) { "test never let the undo finish" }
        }

        @Execute
        open fun charge() {
            throw NonRetryableError("card declined")
        }

        companion object {
            val undoAttempts = AtomicInteger()

            @Volatile var undoHeld = CountDownLatch(1)

            @Volatile var finishUndo = CountDownLatch(1)

            fun reset() {
                undoAttempts.set(0)
                undoHeld = CountDownLatch(1)
                finishUndo = CountDownLatch(1)
            }
        }
    }
}
