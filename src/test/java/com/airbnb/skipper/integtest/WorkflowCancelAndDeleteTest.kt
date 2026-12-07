package com.airbnb.skipper.integtest

import com.airbnb.skipper.CancelledWorkflow
import com.airbnb.skipper.Timer
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.WorkflowOptions
import com.airbnb.skipper.integtest.OperatorTestEnv.Companion.compensationTaskId
import com.airbnb.skipper.integtest.OperatorTestEnv.Companion.timeoutTaskId
import com.airbnb.skipper.internal.scheduler.Task
import java.time.Duration
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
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
 * Cancelling workflows in bulk and deleting a workflow, through `WorkflowsService`.
 *
 * The workflows are waiting on a one-hour timer when the tool is used. The clock is then moved
 * past the timer, so the tests also show what happens when the wait a cancelled or deleted
 * workflow was on comes due.
 */
@Execution(ExecutionMode.SAME_THREAD)
class WorkflowCancelAndDeleteTest {
    private lateinit var env: OperatorTestEnv

    @BeforeEach
    fun setUp() {
        env = OperatorTestEnv()
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun bulkCancelCancelsTheWaitingWorkflowsAndTheyNeverResume() {
        val first = startWaiting()
        val second = startWaiting()
        val leftAlone = startWaiting()
        val completed = env.newId("completed")
        env.start(PipelineWorkflow::class.java, completed).run("audit")
        env.awaitStatus(completed, WorkflowInstance.Status.COMPLETED)
        val unknown = env.newId("unknown")

        val cancelled = env.workflowsService.cancelWorkflows(listOf(first, completed, unknown, second), "order withdrawn")

        assertEquals(listOf(first, second), cancelled, "the completed and the unknown workflow are left out")
        for (id in cancelled) {
            val instance = env.store.getWorkflow(id).get()
            assertEquals(WorkflowInstance.Status.CANCELLED, instance.status)
            val error = instance.flattenResult()!!.error
            assertTrue(error is CancelledWorkflow, error.toString())
            assertEquals("order withdrawn", error!!.message)
            assertNull(env.task(id), "a cancelled workflow has no workflow task")
        }
        assertEquals(WorkflowInstance.Status.COMPLETED, env.status(completed))
        assertEquals("audit", env.store.getWorkflow(completed).get().flattenResult()!!.ok)
        assertFalse(env.store.getWorkflow(unknown).isDefined)
        assertEquals(WorkflowInstance.Status.WAITING, env.status(leftAlone))

        // The hour is up. The workflow that was not cancelled resumes and finishes. By then the
        // timers of the cancelled ones have come due as well.
        env.clock.fastForward(ApprovalWorkflow.WAIT.plusMinutes(1))
        val resumed = env.awaitStatus(leftAlone, WorkflowInstance.Status.COMPLETED)
        assertEquals("timed out", resumed.flattenResult()!!.ok)
        for (id in cancelled) {
            env.await("the timer of cancelled workflow $id has fired") {
                env.task(env.timers(id).single().getUniqueId()) == null && env.task(id) == null
            }
            assertEquals(WorkflowInstance.Status.CANCELLED, env.status(id))
            assertEquals(1, env.checkpoints(id).size, "no action ran after the cancel")
        }
        assertEquals(1, env.backend.calls("after-wait"), "only the workflow that was not cancelled went past its wait")
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun deletingAWaitingWorkflowRemovesItsDataAndItNeverComesBack() {
        val id = startWaitingWithExecutionTimeout()
        val timerTaskId = env.timers(id).single().getUniqueId()

        env.workflowsService.deleteWorkflow(id)

        assertFalse(env.store.getWorkflow(id).isDefined, "the instance is gone")
        assertTrue(env.checkpoints(id).isEmpty(), "its checkpoints are gone")
        assertTrue(env.timers(id).isEmpty(), "its timers are gone")
        assertNull(env.task(id), "its workflow task is gone")
        assertNull(env.task(compensationTaskId(id)))
        assertEquals(0, env.workflowsService.countWorkflowsByStatus(WorkflowInstance.Status.values().map { it.toView() }))

        // The timer task and the execution timeout task of the deleted workflow are still in the
        // scheduler. Both come due here, and neither may bring the workflow back.
        env.clock.fastForward(EXECUTION_TIMEOUT.plusMinutes(1))
        env.runCanaryToCompletion()
        env.await("the timer and timeout tasks of the deleted workflow are gone") {
            env.task(timerTaskId) == null && env.task(timeoutTaskId(id)) == null
        }
        assertFalse(env.store.getWorkflow(id).isDefined, "nothing recreated the workflow")
        assertNull(env.task(id))
        assertEquals(0, env.backend.calls("after-wait"), "the deleted workflow never went past its wait")
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    @Disabled("deleting a workflow leaves its timer tasks and its execution timeout task in the scheduler until they come due")
    fun deletingAWaitingWorkflowLeavesNoSchedulerTaskBehind() {
        val id = startWaitingWithExecutionTimeout()
        val timerTaskId = env.timers(id).single().getUniqueId()

        env.workflowsService.deleteWorkflow(id)

        val leftBehind = listOf(id, compensationTaskId(id), timerTaskId, timeoutTaskId(id)).filter { env.task(it) != null }
        assertEquals(emptyList<String>(), leftBehind, "scheduler tasks of the deleted workflow")
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun deletingACompletedWorkflowRemovesItAndAnUnknownOneIsRejected() {
        val id = env.newId("completed")
        env.start(PipelineWorkflow::class.java, id).run("reserve,charge")
        env.awaitStatus(id, WorkflowInstance.Status.COMPLETED)
        assertEquals(2, env.checkpoints(id).size)

        env.workflowsService.deleteWorkflow(id)

        assertFalse(env.store.getWorkflow(id).isDefined)
        assertTrue(env.checkpoints(id).isEmpty())
        val unknown = env.newId("unknown")
        val error = assertThrows(IllegalArgumentException::class.java) { env.workflowsService.deleteWorkflow(unknown) }
        assertEquals("Workflow not found: $unknown", error.message)
        // The id is free again: a new workflow can be started under it.
        env.start(PipelineWorkflow::class.java, id).run("reserve")
        env.awaitStatus(id, WorkflowInstance.Status.COMPLETED)
        assertEquals(1, env.checkpoints(id).size)
    }

    /** Starts a workflow and waits until it is parked on its one-hour wait. */
    private fun startWaiting(options: WorkflowOptions? = null): String {
        val id = env.newId("waiting")
        env.start(ApprovalWorkflow::class.java, id, options).run()
        env.awaitStatus(id, WorkflowInstance.Status.WAITING)
        assertEquals(Timer.Status.ACTIVE, env.timers(id).single().status)
        assertNotNull(env.task(env.timers(id).single().getUniqueId()), "the wait has a timer task")
        return id
    }

    private fun startWaitingWithExecutionTimeout(): String {
        val id = startWaiting(WorkflowOptions(executionTimeout = EXECUTION_TIMEOUT))
        assertEquals(1, env.checkpoints(id).size)
        assertEquals(Task.Type.EXECUTION_TIMEOUT, env.task(timeoutTaskId(id))!!.type)
        return id
    }

    private companion object {
        val EXECUTION_TIMEOUT: Duration = Duration.ofHours(2)
    }
}
