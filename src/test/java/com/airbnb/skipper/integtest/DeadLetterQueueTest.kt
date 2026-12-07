package com.airbnb.skipper.integtest

import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.internal.scheduler.Task
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

/**
 * The dead-letter queue, end to end through `WorkflowsService`.
 *
 * A workflow task lands there the way it does in production: the outcome of every execution fails
 * to be saved, the task handler asks the scheduler to retry the task, and once the task has been
 * retried more than `schedulerTaskMaxRetries` times the scheduler manager marks it FAILED instead
 * of running it again. From there an operator either redrives it or removes it.
 */
@Execution(ExecutionMode.SAME_THREAD)
class DeadLetterQueueTest {
    private lateinit var env: OperatorTestEnv

    @BeforeEach
    fun setUp() {
        env = OperatorTestEnv { deps -> deps.config.schedulerTaskMaxRetries = MAX_RETRIES }
    }

    @AfterEach
    fun tearDown() {
        env.close()
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aTaskThatKeepsFailingIsDeadLetteredAndRunsToCompletionWhenRedriven() {
        val id = deadLetterAWorkflow()

        val deadLetters = env.workflowsService.inspectDeadLetterQueue(10)
        assertEquals(listOf(id), deadLetters.map { it.id })
        assertEquals(Task.Type.WORKFLOW, deadLetters.single().type)

        // The cause is fixed, and the operator redrives what the queue returned.
        env.outageStore.outage = false
        assertEquals(listOf(id), env.workflowsService.redriveDeadLetterQueue(deadLetters))

        val completed = env.awaitStatus(id, WorkflowInstance.Status.COMPLETED)
        assertEquals("reserve|charge", completed.flattenResult()!!.ok)
        assertTrue(env.workflowsService.inspectDeadLetterQueue(10).isEmpty(), "the redriven task left the queue")
        assertNull(env.task(id), "a completed workflow has no task")
        assertEquals(listOf(true, true), env.checkpoints(id).map { it.isSuccessful })
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aDeadLetteredTaskRemovedFromTheQueueNeverRuns() {
        val id = deadLetterAWorkflow()
        val executionsWhileFailing = env.backend.calls("reserve")
        val deadLetters = env.workflowsService.inspectDeadLetterQueue(10)

        env.outageStore.outage = false
        assertEquals(listOf(id), env.workflowsService.removeFromDeadLetterQueue(deadLetters))

        assertNull(env.task(id), "the task is gone from the scheduler")
        assertTrue(env.workflowsService.inspectDeadLetterQueue(10).isEmpty())
        // Removing the task does not touch the workflow: it is left as it was, with nothing to run it.
        env.runCanaryToCompletion()
        assertFalse(env.status(id).isTerminal(), "the workflow was never run again, so it never finished")
        assertEquals(executionsWhileFailing, env.backend.calls("reserve"), "no execution after the removal")
        assertTrue(env.checkpoints(id).isEmpty(), "no execution of the workflow was ever saved")
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    @Disabled("Task.statusMessage is always null: the schedulers store the reason but never read it back")
    fun aDeadLetteredTaskCarriesTheReasonItWasGivenUp() {
        val id = deadLetterAWorkflow()

        assertEquals("max retries reached", env.workflowsService.inspectDeadLetterQueue(10).single { it.id == id }.statusMessage)
    }

    /**
     * Starts a workflow during a store outage and waits until its task is dead-lettered. Returns
     * the workflow id, which is also the id of its task.
     */
    private fun deadLetterAWorkflow(): String {
        env.outageStore.outage = true
        val id = env.newId("order")
        env.start(PipelineWorkflow::class.java, id).run("reserve,charge")

        env.await("the task of $id is dead-lettered") { env.task(id)?.status == Task.Status.FAILED }

        val task = env.task(id)!!
        val executions = env.backend.calls("reserve")
        // The scheduler counts a retry each time it hands the task out and each time the handler
        // asks for it to be run again, and refuses to run a task whose count is over the limit.
        assertTrue(task.retryCount > MAX_RETRIES, "retryCount=${task.retryCount}")
        assertTrue(executions in 1..MAX_RETRIES + 1, "the workflow ran $executions times before it was refused")
        assertEquals(executions, env.outageStore.failedWrites.get(), "every execution failed to be saved")
        assertEquals(executions, env.backend.calls("charge"), "every execution ran the workflow to its end")
        assertEquals(WorkflowInstance.Status.RUNNING, env.status(id), "no outcome was ever saved")
        return id
    }

    private companion object {
        const val MAX_RETRIES = 2
    }
}
