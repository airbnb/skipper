package com.airbnb.skipper.integtest

import com.airbnb.skipper.Actions
import com.airbnb.skipper.Execute
import com.airbnb.skipper.NonRetryableError
import com.airbnb.skipper.SignalMethod
import com.airbnb.skipper.StateField
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.WorkflowMethod
import com.airbnb.skipper.internal.api.RunRequest
import com.airbnb.skipper.testutils.TestRequestContext
import com.airbnb.skipper.util.ExtraRequestData
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

/**
 * What the sender of a signal gets back, and what the signal leaves behind in the workflow: a
 * handler that returns a value, one that throws, one that itself waits, and one sent on behalf of
 * a different user than the one who started the workflow.
 */
@Execution(ExecutionMode.SAME_THREAD)
class SignalHandlerOutcomeTest {
    private lateinit var runtime: EndToEndRuntime

    @BeforeEach
    fun setUp() {
        SeenUsers.reset()
        runtime = EndToEndRuntime()
    }

    @AfterEach
    fun tearDown() {
        runtime.close()
    }

    private fun startTally(): Pair<String, TallyWorkflow> {
        val id = runtime.startAsync(TallyWorkflow::class.java)
        runtime.await(id, WorkflowInstance.Status.WAITING)
        return id to runtime.factory(TallyWorkflow::class.java, id)
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun theValueASignalHandlerReturnsReachesTheSender() {
        val (id, workflow) = startTally()

        assertEquals(3, workflow.add(3))
        runtime.await(id, WorkflowInstance.Status.WAITING)
        assertEquals(7, workflow.add(4))
        runtime.await(id, WorkflowInstance.Status.WAITING)
        assertEquals(7, runtime.stored(id).state.get("total").get())

        workflow.close()
        runtime.await(id, WorkflowInstance.Status.COMPLETED)
        assertEquals("total 7", runtime.storedResult(id))
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aSignalHandlerThatThrowsFailsTheSenderAndLeavesTheWorkflowWaiting() {
        val (id, workflow) = startTally()
        workflow.add(2)
        runtime.await(id, WorkflowInstance.Status.WAITING)

        val error = assertThrows(NonRetryableError::class.java) { workflow.refuse() }
        assertTrue(error.message!!.contains("this signal is never accepted"), "the handler's message reaches the sender: ${error.message}")

        // The failed signal still wakes the workflow for one run, which finds nothing new and
        // goes back to waiting with the state it had.
        val waiting = runtime.await(id, WorkflowInstance.Status.WAITING)
        assertEquals(2, waiting.state.get("total").get())
        assertEquals(false, waiting.state.get("closed").get())

        // A later signal that works is applied on top of the untouched state.
        assertEquals(7, workflow.add(5))
        runtime.await(id, WorkflowInstance.Status.WAITING)
        workflow.close()
        runtime.await(id, WorkflowInstance.Status.COMPLETED)
        assertEquals("total 7", runtime.storedResult(id))
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    @Disabled(
        "suspected bug: a signal handler that throws after changing state has that half-finished change stored, " +
            "although the sender was told the signal failed",
    )
    fun aSignalHandlerThatThrowsHalfWayLeavesNoPartialStateBehind() {
        val (id, workflow) = startTally()

        assertThrows(NonRetryableError::class.java) { workflow.noteThenFail("half written") }

        // The sender was told the signal failed, so none of it may stick. This is what a persisted
        // signal already guarantees for the same handler.
        val waiting = runtime.await(id, WorkflowInstance.Status.WAITING)
        assertNull(waiting.state.get("note").getOrNull(), "a failed signal must not change the workflow state")

        workflow.close()
        runtime.await(id, WorkflowInstance.Status.COMPLETED)
        assertNull(runtime.stored(id).state.get("note").getOrNull())
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    @Disabled(
        "suspected bug: a signal handler that calls waitUntil makes the sender fail with a bare " +
            "NullPointerException from the workflow proxy",
    )
    fun aSignalHandlerThatWaitsDoesNotFailTheSenderWithANullPointerException() {
        val (id, workflow) = startTally()

        // A signal handler cannot be parked half way, so returning normally and failing with an
        // error that says so are both acceptable. A NullPointerException with no message is not.
        val thrown = runCatching { workflow.addOnceOpened(5) }.exceptionOrNull()
        assertFalse(thrown is NullPointerException, "the sender got $thrown")
        if (thrown != null) {
            assertTrue(!thrown.message.isNullOrBlank(), "the error explains itself: $thrown")
        }

        runtime.await(id, WorkflowInstance.Status.WAITING)
        workflow.close()
        runtime.await(id, WorkflowInstance.Status.COMPLETED)
    }

    /**
     * The same handler sent straight through the engine, which is what a sender that does not wait
     * for a reply does. This pins what is stored today: the signal is reported as delivered with no
     * response, the part of the handler after the wait never runs, and the workflow carries on.
     */
    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aSignalHandlerThatWaitsIsCutShortAtItsWaitAndTheWorkflowCarriesOn() {
        val (id, workflow) = startTally()

        val result =
            runtime.engine.sendSignal(
                RunRequest(id, TallyWorkflow::class.java, "addOnceOpened", 5, null, ExtraRequestData(), null, null, false),
            )
        assertNull(result.signalResponse, "a handler that stops at a wait produces no response")

        val waiting = runtime.await(id, WorkflowInstance.Status.WAITING)
        assertEquals(0, waiting.state.get("total").get(), "the code after the handler's wait did not run")
        assertEquals(1, runtime.store.getTimers(id).size(), "the handler's wait left no timer of its own")

        // Opening the gate later does not bring the cut-short handler back.
        workflow.open()
        assertEquals(0, runtime.await(id, WorkflowInstance.Status.WAITING).state.get("total").get())

        workflow.close()
        runtime.await(id, WorkflowInstance.Status.COMPLETED)
        assertEquals("total 0", runtime.storedResult(id))
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aSignalHandlerRunsWithTheRequestContextTheSignalCarried() {
        val id = startAudited()

        runtime.factory(AuditedWorkflow::class.java, id, APPROVER).approve()
        runtime.await(id, WorkflowInstance.Status.COMPLETED)

        assertEquals("approver", SeenUsers.inTheSignal, "the handler runs as the sender of the signal")
        assertEquals("starter", SeenUsers.beforeTheWait, "the action before the wait did not run again")
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    @Disabled(
        "suspected bug: the request context a signal carries is never stored, so the run the signal " +
            "wakes up through the scheduler still executes its actions with the context the workflow was started with",
    )
    fun actionsThatRunAfterASignalSeeTheRequestContextTheSignalCarried() {
        val id = startAudited()

        runtime.factory(AuditedWorkflow::class.java, id, APPROVER).approve()
        runtime.await(id, WorkflowInstance.Status.COMPLETED)

        assertEquals("approver", SeenUsers.afterTheWait, "the action after the signal runs as the sender of the signal")
        assertEquals(APPROVER, runtime.stored(id).requestContext, "the new context is what is stored from then on")
    }

    private fun startAudited(): String {
        val id = runtime.startAsync(AuditedWorkflow::class.java, requestContext = STARTER)
        runtime.await(id, WorkflowInstance.Status.WAITING)
        assertEquals("starter", SeenUsers.beforeTheWait)
        assertEquals(STARTER, runtime.stored(id).requestContext)
        return id
    }

    /** Keeps a running total until it is closed. */
    open class TallyWorkflow : Workflow() {
        @StateField var total = 0

        @StateField var note: String? = null

        @StateField var opened = false

        @StateField var closed = false

        @WorkflowMethod
        open fun run(): CompletableFuture<String> {
            waitUntil { closed }
            return CompletableFuture.completedFuture("total $total")
        }

        @SignalMethod
        open fun add(amount: Int): Int {
            total += amount
            return total
        }

        @SignalMethod
        open fun refuse() {
            throw IllegalStateException("this signal is never accepted")
        }

        @SignalMethod
        open fun noteThenFail(text: String) {
            note = text
            throw IllegalStateException("failed after writing the note")
        }

        @SignalMethod
        open fun addOnceOpened(amount: Int) {
            waitUntil { opened }
            total += amount
        }

        @SignalMethod
        open fun open() {
            opened = true
        }

        @SignalMethod
        open fun close() {
            closed = true
        }
    }

    /** Records which user each step ran as. */
    open class AuditedWorkflow : Workflow() {
        private val actions = actions(AuditActions::class.java)

        @StateField var approved = false

        @WorkflowMethod
        open fun run(): CompletableFuture<String> {
            actions.beforeTheWait()
            waitUntil { approved }
            actions.afterTheWait()
            return CompletableFuture.completedFuture("done")
        }

        @SignalMethod
        open fun approve() {
            SeenUsers.inTheSignal = SeenUsers.current()
            approved = true
        }
    }

    open class AuditActions : Actions() {
        @Execute
        open fun beforeTheWait(): String {
            SeenUsers.beforeTheWait = SeenUsers.current()
            return "recorded"
        }

        @Execute
        open fun afterTheWait(): String {
            SeenUsers.afterTheWait = SeenUsers.current()
            return "recorded"
        }
    }

    object SeenUsers {
        @Volatile var beforeTheWait: String? = null

        @Volatile var inTheSignal: String? = null

        @Volatile var afterTheWait: String? = null

        fun current(): String? = TestRequestContext.getCurrentRequestContext()?.userId

        fun reset() {
            beforeTheWait = null
            inTheSignal = null
            afterTheWait = null
        }
    }

    private companion object {
        val STARTER: TestRequestContext = TestRequestContext.builder().userId("starter").build()
        val APPROVER: TestRequestContext = TestRequestContext.builder().userId("approver").build()
    }
}
