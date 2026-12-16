package com.airbnb.skipper.integtest

import com.airbnb.skipper.FeatureGate
import com.airbnb.skipper.NonRetryableError
import com.airbnb.skipper.SignalMethod
import com.airbnb.skipper.StateField
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.WorkflowMethod
import com.airbnb.skipper.internal.api.PersistedSignal
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

/**
 * `@SignalMethod(persist = true)` on the feature gates a host gets by default: a signal whose
 * handler fails is kept as a FAILED row, replaying that row once the cause is fixed moves the
 * workflow on without adding a second row, and the kill switch turns the rows off again.
 */
@Execution(ExecutionMode.SAME_THREAD)
class PersistedSignalReplayTest {
    private lateinit var runtime: EndToEndRuntime

    @BeforeEach
    fun setUp() {
        Reviewers.directoryIsDown = false
    }

    @AfterEach
    fun tearDown() {
        runtime.close()
    }

    private fun startWaitingApproval(): String {
        val id = runtime.startAsync(ApprovalWorkflow::class.java)
        runtime.await(id, WorkflowInstance.Status.WAITING)
        return id
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aFailedPersistedSignalIsKeptAndReplayingItAfterTheFixAdvancesTheWorkflow() {
        runtime = EndToEndRuntime()
        val id = startWaitingApproval()
        val waiting = runtime.stored(id)

        Reviewers.directoryIsDown = true
        val workflow = runtime.factory(ApprovalWorkflow::class.java, id)
        val error = assertThrows(NonRetryableError::class.java) { workflow.approve("reviewer") }
        assertTrue(error.message!!.contains("the reviewer directory is down"), "the sender sees the handler's error: ${error.message}")

        val failed = runtime.store.getPersistedSignals(id).toJavaList().single()
        assertEquals(PersistedSignal.Status.FAILED, failed.status)
        assertEquals("approve", failed.signalMethod)
        assertEquals("reviewer", failed.input)
        assertTrue(failed.error!!.contains("the reviewer directory is down"), "the row records why it failed")
        val afterFailure = runtime.stored(id)
        assertEquals(WorkflowInstance.Status.WAITING, afterFailure.status)
        assertEquals(waiting.version, afterFailure.version, "a failed persisted signal does not write the instance")
        assertNull(afterFailure.state.get("approvedBy").getOrNull())

        // The cause is fixed; the operator replays the row that was kept.
        Reviewers.directoryIsDown = false
        runtime.engine.replaySignal(id, failed.id!!)

        runtime.await(id, WorkflowInstance.Status.COMPLETED)
        assertEquals("approved by reviewer", runtime.storedResult(id))
        val replayed = runtime.store.getPersistedSignals(id).toJavaList().single()
        assertEquals(failed.id, replayed.id, "the replay reused the row instead of adding one")
        assertEquals(PersistedSignal.Status.EXECUTED, replayed.status)
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun replayingAnUnknownSignalOrAnUnknownWorkflowThrows() {
        runtime = EndToEndRuntime()
        val id = startWaitingApproval()
        val waiting = runtime.stored(id)

        val noSuchSignal = assertThrows(IllegalArgumentException::class.java) { runtime.engine.replaySignal(id, 987_654_321L) }
        assertTrue(noSuchSignal.message!!.contains("987654321"), "the error names the signal: ${noSuchSignal.message}")

        val unknownId = "never-started-${UUID.randomUUID()}"
        val noSuchWorkflow = assertThrows(IllegalArgumentException::class.java) { runtime.engine.replaySignal(unknownId, 1L) }
        assertTrue(noSuchWorkflow.message!!.contains(unknownId), "the error names the workflow: ${noSuchWorkflow.message}")

        assertTrue(runtime.store.getPersistedSignals(id).isEmpty)
        assertEquals(waiting.version, runtime.stored(id).version, "a replay that finds nothing changes nothing")
        assertEquals(WorkflowInstance.Status.WAITING, runtime.stored(id).status)
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun withSignalPersistenceSwitchedOffAPersistedSignalRunsAndWritesNoRow() {
        runtime = EndToEndRuntime(mapOf(FeatureGate.Keys.DISABLE_SIGNAL_PERSISTENCE to true))
        val id = startWaitingApproval()

        runtime.factory(ApprovalWorkflow::class.java, id).approve("reviewer")

        runtime.await(id, WorkflowInstance.Status.COMPLETED)
        assertEquals("approved by reviewer", runtime.storedResult(id))
        assertTrue(runtime.store.getPersistedSignals(id).isEmpty, "the kill switch stops signals being recorded")
    }

    /** Waits for an approval, which is recorded durably before it is applied. */
    open class ApprovalWorkflow : Workflow() {
        @StateField var approvedBy: String? = null

        @WorkflowMethod
        open fun run(): CompletableFuture<String> {
            waitUntil { approvedBy != null }
            return CompletableFuture.completedFuture("approved by $approvedBy")
        }

        @SignalMethod(persist = true)
        open fun approve(reviewer: String) {
            check(!Reviewers.directoryIsDown) { "the reviewer directory is down" }
            approvedBy = reviewer
        }
    }

    /** Stands in for a dependency of the signal handler that the test can break and repair. */
    object Reviewers {
        @Volatile var directoryIsDown = false
    }
}
