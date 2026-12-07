package com.airbnb.skipper.integtest

import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.api.WorkflowInstanceStatusView
import com.airbnb.skipper.internal.CheckpointTag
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
 * The `WorkflowsService` tools that get a stuck or failed workflow going again: re-executing a
 * workflow that exhausted its retries, resetting one from ERROR, and rewinding one to a checkpoint.
 *
 * Each workflow is stuck for a real reason: the step its action calls is down. The step is then
 * brought back up, the tool is used, and the workflow has to finish without repeating the actions
 * that had already succeeded.
 */
@Execution(ExecutionMode.SAME_THREAD)
class WorkflowRecoveryToolsTest {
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
    fun aWorkflowThatExhaustedItsRetriesIsListedAndCompletesWhenReExecuted() {
        env.backend.takeDown("ship")
        val id = env.newId("parked")
        env.start(ParkingWorkflow::class.java, id).run()
        env.awaitStatus(id, WorkflowInstance.Status.RETRIES_EXHAUSTED)
        assertNull(env.task(id), "a parked workflow has no task: nothing runs it again on its own")

        val parked = env.workflowsService.findWorkflowsWithExhaustedRetries(10)
        assertEquals(listOf(id), parked.map { it.id })
        assertEquals(WorkflowInstanceStatusView.RETRIES_EXHAUSTED, parked.single().status)

        env.backend.bringUp("ship")
        val shipCallsWhileDown = env.backend.calls("ship")
        val outcome = env.workflowsService.reExecuteWorkflows(listOf(id))
        assertEquals(setOf(id), outcome.keys)
        assertFalse(outcome.getValue(id).isPresent, "re-executing a parked workflow is accepted")

        val completed = env.awaitStatus(id, WorkflowInstance.Status.COMPLETED)
        assertEquals("reserve|ship", completed.flattenResult()!!.ok)
        assertEquals(1, env.backend.calls("reserve"), "the step that had succeeded was replayed, not run again")
        assertEquals(shipCallsWhileDown + 1, env.backend.calls("ship"))
        assertTrue(env.workflowsService.findWorkflowsWithExhaustedRetries(10).isEmpty())
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun reExecutingATerminalOrUnknownWorkflowIsReportedPerId() {
        env.backend.takeDown("ship")
        val parkedId = env.newId("parked")
        env.start(ParkingWorkflow::class.java, parkedId).run()
        env.awaitStatus(parkedId, WorkflowInstance.Status.RETRIES_EXHAUSTED)
        val completedId = env.newId("completed")
        env.start(PipelineWorkflow::class.java, completedId).run("audit")
        env.awaitStatus(completedId, WorkflowInstance.Status.COMPLETED)
        val unknownId = env.newId("unknown")
        env.backend.bringUp("ship")

        val outcome = env.workflowsService.reExecuteWorkflows(listOf(completedId, unknownId, parkedId))

        assertEquals(setOf(completedId, unknownId, parkedId), outcome.keys)
        val terminalFailure = outcome.getValue(completedId).get()
        assertTrue(terminalFailure is IllegalStateException, terminalFailure.toString())
        assertTrue(terminalFailure.message!!.contains("Cannot re-execute a terminal workflow instance"), terminalFailure.message)
        val unknownFailure = outcome.getValue(unknownId).get()
        assertTrue(unknownFailure is IllegalArgumentException, unknownFailure.toString())
        assertTrue(unknownFailure.message!!.contains("workflow instance not found"), unknownFailure.message)
        assertFalse(outcome.getValue(parkedId).isPresent, "the failures of the others do not stop the valid one")

        env.awaitStatus(parkedId, WorkflowInstance.Status.COMPLETED)
        assertEquals(WorkflowInstance.Status.COMPLETED, env.status(completedId))
        assertNull(env.task(completedId), "nothing was scheduled for the terminal workflow")
        assertNull(env.task(unknownId), "nothing was scheduled for the unknown id")
        assertEquals(1, env.backend.calls("audit"), "the completed workflow did not run again")
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aWorkflowResetFromErrorReplaysAndRunsOnlyTheActionThatFailed() {
        env.backend.takeDown("charge")
        val id = env.newId("failed")
        env.start(PipelineWorkflow::class.java, id).run("reserve,charge,ship")
        env.awaitStatus(id, WorkflowInstance.Status.ERROR)
        assertEquals(listOf(true, false), env.checkpoints(id).map { it.isSuccessful })
        val completedId = env.newId("completed")
        env.start(PipelineWorkflow::class.java, completedId).run("audit")
        env.awaitStatus(completedId, WorkflowInstance.Status.COMPLETED)
        val unknownId = env.newId("unknown")

        env.backend.bringUp("charge")
        val reset = env.workflowsService.resetWorkflowsFromError(listOf(completedId, id, unknownId))

        assertEquals(listOf(id), reset, "only the workflow in ERROR is reset")
        val completed = env.awaitStatus(id, WorkflowInstance.Status.COMPLETED)
        assertEquals("reserve|charge|ship", completed.flattenResult()!!.ok)
        assertEquals(1, env.backend.calls("reserve"), "the action that had succeeded was replayed, not run again")
        assertEquals(2, env.backend.calls("charge"), "the failed action ran once more")
        assertEquals(1, env.backend.calls("ship"))
        assertEquals(listOf(true, true, true), env.checkpoints(id).map { it.isSuccessful })
        assertEquals(WorkflowInstance.Status.COMPLETED, env.status(completedId), "a workflow not in ERROR is left alone")
        assertEquals(1, env.backend.calls("audit"))
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun rewindingToAPositionalCheckpointRunsTheWorkflowAgainFromThatAction() {
        env.backend.takeDown("charge")
        val id = env.newId("failed")
        env.start(PipelineWorkflow::class.java, id).run("reserve,charge,ship")
        env.awaitStatus(id, WorkflowInstance.Status.ERROR)
        // The three steps are calls to one action method, so only their position tells them apart.
        assertEquals(listOf(0L, 1L), env.checkpoints(id).map { it.checkpointTag.iteration })
        assertTrue(env.checkpoints(id).all { it.checkpointTag.checkpointName == null })

        env.backend.bringUp("charge")
        val rewound = env.workflowsService.rewindWorkflow(id, positionalTag(id, iteration = 1))

        assertEquals(WorkflowInstance.Status.RUNNING, rewound.status)
        val completed = env.awaitStatus(id, WorkflowInstance.Status.COMPLETED)
        assertEquals("reserve|charge|ship", completed.flattenResult()!!.ok)
        assertEquals(1, env.backend.calls("reserve"), "the action before the pivot was replayed, not run again")
        assertEquals(2, env.backend.calls("charge"), "the pivot action ran again")
        assertEquals(1, env.backend.calls("ship"))
        assertEquals(listOf(0L, 1L, 2L), env.checkpoints(id).map { it.checkpointTag.iteration })
        assertTrue(env.checkpoints(id).all { it.isSuccessful })
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun rewindingACompletedWorkflowRunsItAgainFromThePivot() {
        val id = env.newId("completed")
        env.start(PipelineWorkflow::class.java, id).run("reserve,charge,ship")
        env.awaitStatus(id, WorkflowInstance.Status.COMPLETED)

        // Rewinding has no status precondition: a workflow that finished can be taken back too.
        val rewound = env.workflowsService.rewindWorkflow(id, positionalTag(id, iteration = 1))

        assertEquals(WorkflowInstance.Status.RUNNING, rewound.status)
        assertFalse(rewound.result.isDone, "the result of the finished run is cleared")
        val completed = env.awaitStatus(id, WorkflowInstance.Status.COMPLETED)
        assertEquals("reserve|charge|ship", completed.flattenResult()!!.ok)
        assertEquals(1, env.backend.calls("reserve"), "the action before the pivot was replayed, not run again")
        assertEquals(2, env.backend.calls("charge"), "the pivot action ran again")
        assertEquals(2, env.backend.calls("ship"), "so did the action after it")
        assertEquals(3, env.checkpoints(id).size)
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun rewindingToACheckpointThatDoesNotExistIsRejectedAndChangesNothing() {
        env.backend.takeDown("charge")
        val id = env.newId("failed")
        env.start(NamedStepsWorkflow::class.java, id).run()
        val failed = env.awaitStatus(id, WorkflowInstance.Status.ERROR)
        val checkpointsBefore = env.checkpoints(id)
        assertEquals(listOf("reserve-step", "charge-step"), checkpointsBefore.map { it.checkpointTag.checkpointName })
        env.backend.bringUp("charge")

        val unknownName =
            assertThrows(IllegalArgumentException::class.java) { env.workflowsService.rewindWorkflow(id, "no-such-step") }
        assertEquals("No checkpoint named 'no-such-step' found for workflow $id", unknownName.message)

        val unknownPosition =
            assertThrows(IllegalArgumentException::class.java) {
                env.workflowsService.rewindWorkflow(id, positionalTag(id, iteration = 7))
            }
        assertTrue(unknownPosition.message!!.contains("Pivot checkpoint not found"), unknownPosition.message)

        val unknownWorkflow = env.newId("unknown")
        assertThrows(IllegalArgumentException::class.java) {
            env.workflowsService.rewindWorkflow(unknownWorkflow, positionalTag(unknownWorkflow, iteration = 0))
        }

        env.runCanaryToCompletion()
        val after = env.store.getWorkflow(id).get()
        assertEquals(WorkflowInstance.Status.ERROR, after.status)
        assertEquals(failed.version, after.version, "the workflow row was not touched")
        assertEquals(checkpointsBefore, env.checkpoints(id))
        assertNull(env.task(id), "nothing was scheduled")
        assertEquals(1, env.backend.calls("charge"), "the workflow did not run again")
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    @Disabled("a positional pivot also matches a named checkpoint of the same action method, so the rewind goes back too far")
    fun rewindingToAPositionalCheckpointLeavesAnEarlierNamedCheckpointOfTheSameActionAlone() {
        env.backend.takeDown("ship")
        val id = env.newId("failed")
        env.start(MixedStepsWorkflow::class.java, id).run()
        env.awaitStatus(id, WorkflowInstance.Status.ERROR)
        val chargeTag = env.checkpoints(id)[1].checkpointTag
        assertEquals(listOf("reserve-step", null, null), env.checkpoints(id).map { it.checkpointTag.checkpointName })
        assertEquals("step", chargeTag.actionMethod)

        // The pivot is the stored tag of "charge", a positional checkpoint. "reserve" ran before it
        // under a name, so it is not the pivot and not after it: it has to survive the rewind.
        env.backend.bringUp("ship")
        env.workflowsService.rewindWorkflow(id, chargeTag)

        val completed = env.awaitStatus(id, WorkflowInstance.Status.COMPLETED)
        assertEquals("reserve|charge|ship", completed.flattenResult()!!.ok)
        assertEquals(1, env.backend.calls("reserve"), "the named action before the pivot was replayed, not run again")
        assertEquals(2, env.backend.calls("charge"), "the pivot action ran again")
        assertEquals(2, env.backend.calls("ship"))
    }

    private fun positionalTag(
        workflowId: String,
        iteration: Long,
    ): CheckpointTag =
        CheckpointTag.builder()
            .workflowId(workflowId)
            .actionClass(StepActions::class.java)
            .actionMethod("step")
            .iteration(iteration)
            .build()
}
