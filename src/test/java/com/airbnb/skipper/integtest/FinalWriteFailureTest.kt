package com.airbnb.skipper.integtest

import com.airbnb.skipper.ComponentFactory
import com.airbnb.skipper.SignalMethod
import com.airbnb.skipper.StateField
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.WorkflowMethod
import com.airbnb.skipper.internal.InternalError
import com.airbnb.skipper.internal.SkipperEngine
import com.airbnb.skipper.internal.SkipperSchedulerManager
import com.airbnb.skipper.internal.api.RunRequest
import com.airbnb.skipper.internal.scheduler.Scheduler
import com.airbnb.skipper.internal.scheduler.Task
import com.airbnb.skipper.internal.scheduler.sqlite.SqliteScheduler
import com.airbnb.skipper.internal.storage.WorkflowStore
import com.airbnb.skipper.testutils.TestHelper
import com.airbnb.skipper.testutils.TestRequestContext
import com.airbnb.skipper.testutils.TestRuntime
import com.airbnb.skipper.util.ExtraRequestData
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

/**
 * A workflow's final remove that storage rolled back is tried again, so its row is released and a
 * later signal is not held off by the lease. A remove that keeps failing, or that failed at commit,
 * leaves the row in place.
 */
@Execution(ExecutionMode.SAME_THREAD)
class FinalWriteFailureTest {
    /** How storage reports the failure: a statement the scheduler rolled back, or a failed commit. */
    enum class Failure(val error: () -> Exception) {
        STATEMENT({ InternalError("unable to delete task") }),
        COMMIT({ SQLException("connection lost during commit", "08S01") }),
    }

    /** Fails the first [failures] removes of a WORKFLOW task with [failure]. */
    class FailingRemoveScheduler(
        private val delegate: Scheduler,
        private val failures: Int,
        private val failure: Failure,
    ) : Scheduler by delegate {
        val failedRemoves = AtomicInteger()

        override fun <T> remove(task: Task<T>) {
            if (task.type == Task.Type.WORKFLOW && failedRemoves.get() < failures) {
                failedRemoves.incrementAndGet()
                throw failure.error()
            }
            delegate.remove(task)
        }
    }

    open class ApprovalWorkflow : Workflow() {
        @StateField var approvedBy: String? = null

        @WorkflowMethod
        open fun run(): CompletableFuture<String> {
            waitUntil { approvedBy != null }
            return CompletableFuture.completedFuture("approved by $approvedBy")
        }

        @SignalMethod
        open fun approve(who: String) {
            approvedBy = who
        }
    }

    private lateinit var scheduler: FailingRemoveScheduler
    private lateinit var engine: SkipperEngine
    private lateinit var store: WorkflowStore
    private lateinit var manager: SkipperSchedulerManager
    private val requestContext: Any = TestRequestContext.builder().build()

    private fun start(
        failures: Int,
        failure: Failure = Failure.STATEMENT,
    ) {
        val deps = TestRuntime()
        // Long enough that a wake-up held off by the lease would fail the test's waits.
        deps.config.schedulerTaskLeaseDuration = Duration.ofSeconds(30)
        deps.config.scheduler =
            ComponentFactory { config ->
                FailingRemoveScheduler(SqliteScheduler.Factory().create(config), failures, failure).also { scheduler = it }
            }
        val runtime = deps.runtime
        engine = runtime.skipperEngine.get()
        store = runtime.workflowStore.get()
        manager = runtime.skipperSchedulerManager.get()
        manager.start()
    }

    @AfterEach
    fun tearDown() {
        if (::manager.isInitialized) manager.forceStop()
    }

    private fun startWaitingWorkflow(): String {
        val id = "approval-${System.nanoTime()}"
        engine.startWorkflow(
            RunRequest.builder()
                .workflowId(id)
                .workflowClass(ApprovalWorkflow::class.java)
                .workflowMethod("run")
                .requestContext(requestContext)
                .extraRequestData(ExtraRequestData())
                .build(),
        )
        TestHelper(engine, scheduler, id).waitForCondition { scheduler.failedRemoves.get() > 0 }
        return id
    }

    @Test
    fun aRemoveThatFailsOnceStillReleasesTheRowSoASignalResumesTheWorkflow() {
        start(failures = 1)
        val id = startWaitingWorkflow()
        val helper = TestHelper(engine, scheduler, id)
        // Each wait gives up after about 20 seconds (200 tries, 100 ms apart), inside the 30 second lease.
        helper.waitForCondition { scheduler.getTask<Any>(id).isEmpty }
        assertEquals(WorkflowInstance.Status.WAITING, store.getWorkflow(id).get().status)

        engine.sendSignal(RunRequest(id, ApprovalWorkflow::class.java, "approve", "reviewer", requestContext, ExtraRequestData(), null, null, false))
        val done = helper.waitForWorkflowToReachStatus(setOf(WorkflowInstance.Status.COMPLETED))
        @Suppress("UNCHECKED_CAST")
        assertEquals("approved by reviewer", (done.result.get() as CompletableFuture<String>).get())
    }

    @Test
    fun aRemoveThatKeepsFailingLeavesTheRowToRunWhenItsLeaseExpires() {
        start(failures = Int.MAX_VALUE)
        val id = startWaitingWorkflow()
        // The manager tries the final write three times before it gives up.
        TestHelper(engine, scheduler, id).waitForCondition { scheduler.failedRemoves.get() == 3 }
        assertTrue(scheduler.getTask<Any>(id).isDefined, "the row must survive so the task is still delivered")
    }

    @Test
    fun aRemoveThatFailedAtCommitIsNotTriedAgain() {
        // The commit may have gone through, and a later schedule may since have re-created the row.
        start(failures = 1, failure = Failure.COMMIT)
        val id = startWaitingWorkflow()
        // A retry would follow the failure at once; this waits well past that.
        Thread.sleep(1000)
        assertEquals(1, scheduler.failedRemoves.get())
        assertTrue(scheduler.getTask<Any>(id).isDefined, "the row must survive so the task is still delivered")
    }
}
