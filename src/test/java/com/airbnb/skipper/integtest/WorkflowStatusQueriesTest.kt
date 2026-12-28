package com.airbnb.skipper.integtest

import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.api.WorkflowInstanceStatusView
import java.time.Duration
import java.util.Optional
import java.util.concurrent.TimeUnit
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
 * The read side of `WorkflowsService`: counting workflows by status, and finding the latest run of
 * a key and whether a next run may start. Every workflow gets to its status by running.
 */
@Execution(ExecutionMode.SAME_THREAD)
class WorkflowStatusQueriesTest {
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
    fun workflowsAreCountedByTheStatusTheyReached() {
        env.backend.takeDown("charge")
        env.backend.takeDown("ship")
        repeat(2) { startAndAwait(PipelineWorkflow::class.java, WorkflowInstance.Status.COMPLETED) { it.run("reserve") } }
        repeat(3) { startAndAwait(ApprovalWorkflow::class.java, WorkflowInstance.Status.WAITING) { it.run() } }
        startAndAwait(PipelineWorkflow::class.java, WorkflowInstance.Status.ERROR) { it.run("reserve,charge") }
        startAndAwait(ParkingWorkflow::class.java, WorkflowInstance.Status.RETRIES_EXHAUSTED) { it.run() }
        val toCancel = startAndAwait(ApprovalWorkflow::class.java, WorkflowInstance.Status.WAITING) { it.run() }
        assertEquals(listOf(toCancel), env.workflowsService.cancelWorkflows(listOf(toCancel), "not needed"))

        assertEquals(2, count(WorkflowInstanceStatusView.COMPLETED))
        assertEquals(3, count(WorkflowInstanceStatusView.WAITING))
        assertEquals(1, count(WorkflowInstanceStatusView.ERROR))
        assertEquals(1, count(WorkflowInstanceStatusView.RETRIES_EXHAUSTED))
        assertEquals(1, count(WorkflowInstanceStatusView.CANCELLED))
        assertEquals(0, count(WorkflowInstanceStatusView.TIMEOUT))
        assertEquals(0, count(WorkflowInstanceStatusView.RUNNING, WorkflowInstanceStatusView.CREATED))
        assertEquals(4, count(WorkflowInstanceStatusView.ERROR, WorkflowInstanceStatusView.WAITING), "statuses add up")
        assertEquals(8, count(*WorkflowInstanceStatusView.values()))
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun noNextRunWhileTheLatestRunIsWaiting() {
        val key = env.newId("approval")
        env.start(PipelineWorkflow::class.java, key).run("reserve")
        env.awaitStatus(key, WorkflowInstance.Status.COMPLETED)
        val secondRun = env.workflowsService.nextRunId(key).get()
        assertEquals("${key}_r2", secondRun)
        env.start(ApprovalWorkflow::class.java, secondRun).run()
        env.awaitStatus(secondRun, WorkflowInstance.Status.WAITING)

        assertEquals(Optional.empty<String>(), env.workflowsService.nextRunId(key))
        val latest = env.workflowsService.findLatestRun(key).get()
        assertEquals(secondRun, latest.id)
        assertEquals(WorkflowInstanceStatusView.WAITING, latest.status)

        // Once the waiting run is approved and finishes, the key is free for a third run.
        val run = env.handle(ApprovalWorkflow::class.java, secondRun)
        run.markReviewed()
        run.approve()
        env.awaitStatus(secondRun, WorkflowInstance.Status.COMPLETED)
        assertEquals(Optional.of("${key}_r3"), env.workflowsService.nextRunId(key))
        assertEquals(WorkflowInstanceStatusView.COMPLETED, env.workflowsService.findLatestRun(key).get().status)
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun noNextRunWhileTheLatestRunIsParkedWithItsRetriesExhausted() {
        env.backend.takeDown("ship")
        val key = env.newId("shipment")
        env.start(ParkingWorkflow::class.java, key).run()
        env.awaitStatus(key, WorkflowInstance.Status.RETRIES_EXHAUSTED)

        assertEquals(Optional.empty<String>(), env.workflowsService.nextRunId(key), "a parked run is not finished")
        val latest = env.workflowsService.findLatestRun(key).get()
        assertEquals(key, latest.id)
        assertEquals(WorkflowInstanceStatusView.RETRIES_EXHAUSTED, latest.status)

        env.backend.bringUp("ship")
        assertFalse(env.workflowsService.reExecuteWorkflows(listOf(key)).getValue(key).isPresent)
        env.awaitStatus(key, WorkflowInstance.Status.COMPLETED)
        assertEquals(Optional.of("${key}_r2"), env.workflowsService.nextRunId(key))
    }

    @Test
    @Timeout(value = 4, unit = TimeUnit.MINUTES)
    fun noNextRunWhileTheLatestRunIsInErrorAndStillToBeCompensated() {
        env.backend.takeDown("charge")
        // A failed run with nothing to undo is finished: the next run may start.
        val plainKey = env.newId("plain")
        env.start(PipelineWorkflow::class.java, plainKey).run("reserve,charge")
        env.awaitStatus(plainKey, WorkflowInstance.Status.ERROR)
        assertEquals(Optional.of("${plainKey}_r2"), env.workflowsService.nextRunId(plainKey))

        // A failed run that reserved something first is in ERROR too, but its reservation is still
        // to be undone. The undo is held here so that the run stays in that state.
        env.backend.hold("undo-reserve")
        val key = env.newId("compensated")
        env.start(CompensatedWorkflow::class.java, key).run()
        assertTrue(env.backend.awaitHeld("undo-reserve", COMPENSATION_START_LIMIT), "the compensation never started")

        assertEquals(WorkflowInstance.Status.ERROR, env.status(key))
        assertEquals(Optional.empty<String>(), env.workflowsService.nextRunId(key), "the run is not finished until compensated")
        val latest = env.workflowsService.findLatestRun(key).get()
        assertEquals(key, latest.id)
        assertEquals(WorkflowInstanceStatusView.ERROR, latest.status)

        env.backend.release("undo-reserve")
        env.await("the run of $key is compensated") { env.status(key) == WorkflowInstance.Status.COMPENSATION_COMPLETED }
        assertEquals(Optional.of("${key}_r2"), env.workflowsService.nextRunId(key))
        assertEquals(WorkflowInstanceStatusView.COMPENSATION_COMPLETED, env.workflowsService.findLatestRun(key).get().status)
        assertEquals(1, env.backend.calls("undo-reserve"))
    }

    private fun count(vararg statuses: WorkflowInstanceStatusView): Long = env.workflowsService.countWorkflowsByStatus(statuses.toList())

    private fun <T : Workflow> startAndAwait(
        workflowClass: Class<T>,
        status: WorkflowInstance.Status,
        run: (T) -> Unit,
    ): String {
        val id = env.newId(status.name.lowercase())
        run(env.start(workflowClass, id))
        env.awaitStatus(id, status)
        return id
    }

    private companion object {
        // A compensation that is picked up before the ERROR status is saved is put back for 30 seconds.
        val COMPENSATION_START_LIMIT: Duration = Duration.ofSeconds(90)
    }
}
