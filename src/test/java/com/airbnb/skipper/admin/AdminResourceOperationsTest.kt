package com.airbnb.skipper.admin

import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.integtest.ApprovalWorkflow
import com.airbnb.skipper.integtest.NamedStepsWorkflow
import com.airbnb.skipper.integtest.OperatorTestEnv
import com.airbnb.skipper.integtest.ParkingWorkflow
import com.airbnb.skipper.integtest.PipelineWorkflow
import com.airbnb.skipper.integtest.StepActions
import com.airbnb.skipper.internal.api.PersistedSignal
import com.airbnb.skipper.internal.scheduler.Task
import com.airbnb.skipper.testutils.TestRuntime
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.util.concurrent.TimeUnit
import javax.ws.rs.WebApplicationException
import javax.ws.rs.core.Response
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

/**
 * The admin resource's operations, called on a real runtime the way the bundled admin UI calls
 * them. Each test brings real workflows into the state the operation is for, calls the resource
 * method, and checks both what it did to the store and the scheduler and the JSON it answered.
 */
@Execution(ExecutionMode.SAME_THREAD)
class AdminResourceOperationsTest {
    private lateinit var env: OperatorTestEnv
    private lateinit var admin: AdminResource
    private val mapper = ObjectMapper()

    private fun start(customize: (TestRuntime) -> Unit = {}) {
        env = OperatorTestEnv(customize)
        admin = env.runtime.adminResource.get()
    }

    @AfterEach
    fun tearDown() {
        if (::env.isInitialized) env.close()
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun cancelCancelsAWaitingWorkflowAndRefusesAFinishedOne() {
        start()
        val id = startWaiting()

        val body = json(admin.cancelWorkflowInstance(id))

        assertEquals(id, body["instance"]["workflow_id"].asText(), body.toString())
        assertEquals("CANCELLED", body["instance"]["status"].asText(), body.toString())
        assertEquals(listOf("checkpoints", "instance", "tasks", "timers"), body.fieldNames().asSequence().sorted().toList())
        assertEquals(WorkflowInstance.Status.CANCELLED, env.status(id))
        assertNull(env.task(id))

        val again = assertThrows(WebApplicationException::class.java) { admin.cancelWorkflowInstance(id) }
        assertEquals(500, again.response.status)
        assertEquals("Workflow is already in a terminal state", errorMessage(again))
        val unknown = assertThrows(WebApplicationException::class.java) { admin.cancelWorkflowInstance(env.newId("unknown")) }
        assertEquals("Workflow not found", errorMessage(unknown))
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun theDeadLetterQueueIsListedAndATaskCanBeRequeuedOrDequeued() {
        start { it.config.schedulerTaskMaxRetries = MAX_RETRIES }
        val (requeued, dequeued) = deadLetter(2)

        val tasks = json(admin.getDeadLetterQueue())["tasks"]
        assertEquals(setOf(requeued, dequeued), tasks.map { it["id"].asText() }.toSet(), tasks.toString())
        for (task in tasks) {
            assertEquals("FAILED", task["status"].asText(), task.toString())
            assertEquals("WORKFLOW", task["type"].asText(), task.toString())
            assertTrue(task["retry_count"].asInt() > MAX_RETRIES, task.toString())
        }
        assertEquals(2, json(admin.getDashboardStats())["dlq_tasks_count"].asInt())

        env.outageStore.outage = false
        admin.requeueTask(requeued)
        admin.dequeueTask(dequeued)

        env.awaitStatus(requeued, WorkflowInstance.Status.COMPLETED)
        assertNull(env.task(dequeued), "the dequeued task is gone")
        assertEquals(WorkflowInstance.Status.RUNNING, env.status(dequeued), "dequeuing a task does not touch its workflow")
        assertEquals(0, json(admin.getDeadLetterQueue())["tasks"].size())

        // A task that is not dead-lettered cannot be requeued, and one that does not exist cannot be dequeued.
        val notFailed = assertThrows(WebApplicationException::class.java) { admin.requeueTask(dequeued) }
        assertEquals("Task not found with id: $dequeued", errorMessage(notFailed))
        val notFound = assertThrows(WebApplicationException::class.java) { admin.dequeueTask(dequeued) }
        assertEquals("Task not found", errorMessage(notFound))
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun bulkRedriveAndBulkRemoveReportEachTask() {
        start { it.config.schedulerTaskMaxRetries = MAX_RETRIES }
        val (redriven, removed) = deadLetter(2)
        val unknown = env.newId("unknown")
        env.outageStore.outage = false

        val redrive = json(admin.bulkRedriveTasks(listOf(redriven, unknown)))
        assertEquals(listOf(redriven), redrive["successful"].map { it.asText() }, redrive.toString())
        assertEquals(listOf(unknown), redrive["failed"].map { it.asText() }, redrive.toString())
        env.awaitStatus(redriven, WorkflowInstance.Status.COMPLETED)

        val remove = json(admin.bulkRemoveTasks(listOf(unknown, removed)))
        assertEquals(listOf(removed), remove["successful"].map { it.asText() }, remove.toString())
        assertEquals(listOf(unknown), remove["failed"].map { it.asText() }, remove.toString())
        assertNull(env.task(removed))
        assertEquals(0, json(admin.getDeadLetterQueue())["tasks"].size())
        assertEquals(WorkflowInstance.Status.RUNNING, env.status(removed))
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun workflowsBehindDeadLetteredTasksCanBeCancelledInBulk() {
        start { it.config.schedulerTaskMaxRetries = MAX_RETRIES }
        val (first, second) = deadLetter(2)
        val unknown = env.newId("unknown")
        env.outageStore.outage = false

        val body = json(admin.bulkCancelWorkflowsFromDLQ(listOf(first, unknown, second)))

        assertEquals(listOf(first, second), body["successful"].map { it.asText() }, body.toString())
        assertEquals(listOf(unknown), body["failed"].map { it.asText() }, body.toString())
        for (id in listOf(first, second)) {
            assertEquals(WorkflowInstance.Status.CANCELLED, env.status(id))
            assertNull(env.task(id), "cancelling the workflow removed its dead-lettered task")
        }
        assertEquals(0, json(admin.getDeadLetterQueue())["tasks"].size())
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun exhaustedRetriesAreListedAndBulkRetryReExecutesThem() {
        start()
        env.backend.takeDown("ship")
        val older = startParked()
        val newer = startParked()
        val completed = startCompleted()
        val unknown = env.newId("unknown")

        val listed = json(admin.getWorkflowsWithExhaustedRetries(null, null))["workflows"]
        assertEquals(setOf(older, newer), listed.map { it["workflow_id"].asText() }.toSet(), listed.toString())
        assertTrue(listed.all { it["status"].asText() == "RETRIES_EXHAUSTED" }, listed.toString())
        assertEquals(ParkingWorkflow::class.java.name, listed[0]["workflow_class"].asText(), listed.toString())
        val oldestFirst = json(admin.getWorkflowsWithExhaustedRetries("UPDATED_AT", "ASC"))["workflows"]
        assertEquals(listOf(older, newer), oldestFirst.map { it["workflow_id"].asText() })
        val newestFirst = json(admin.getWorkflowsWithExhaustedRetries("UPDATED_AT", "DESC"))["workflows"]
        assertEquals(listOf(newer, older), newestFirst.map { it["workflow_id"].asText() })
        val badSort = assertThrows(WebApplicationException::class.java) { admin.getWorkflowsWithExhaustedRetries("COLOUR", null) }
        assertEquals(400, badSort.response.status)
        assertEquals(2, json(admin.getDashboardStats())["exhausted_retries_count"].asInt())

        env.backend.bringUp("ship")
        val retry = json(admin.bulkRetryWorkflows(listOf(older, completed, unknown, newer)))

        assertEquals(setOf(older, newer), retry["successful"].map { it.asText() }.toSet(), retry.toString())
        assertEquals(setOf(completed, unknown), retry["failed"].map { it.asText() }.toSet(), retry.toString())
        env.awaitStatus(older, WorkflowInstance.Status.COMPLETED)
        env.awaitStatus(newer, WorkflowInstance.Status.COMPLETED)
        assertEquals(0, json(admin.getWorkflowsWithExhaustedRetries(null, null))["workflows"].size())
        assertEquals(2, env.backend.calls("reserve"), "each parked workflow ran its first step once")
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun bulkCancelReportsWhichWorkflowsWereCancelled() {
        start()
        val first = startWaiting()
        val second = startWaiting()
        val completed = startCompleted()
        val unknown = env.newId("unknown")

        val body = json(admin.bulkCancelWorkflows(listOf(first, completed, unknown, second)))

        assertEquals(listOf(first, second), body["successful"].map { it.asText() }, body.toString())
        assertEquals(listOf(completed, unknown), body["failed"].map { it.asText() }, body.toString())
        assertEquals(WorkflowInstance.Status.CANCELLED, env.status(first))
        assertEquals(WorkflowInstance.Status.CANCELLED, env.status(second))
        assertEquals(WorkflowInstance.Status.COMPLETED, env.status(completed))
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun deleteRemovesTheWorkflowAndItsData() {
        start()
        val id = startWaiting()

        val response = admin.deleteWorkflowInstance(id)

        assertEquals(200, response.status)
        assertNull(response.entity, "delete answers with an empty body")
        assertFalse(env.store.getWorkflow(id).isDefined)
        assertTrue(env.checkpoints(id).isEmpty())
        assertTrue(env.timers(id).isEmpty())
        assertNull(env.task(id))
        assertThrows(IllegalArgumentException::class.java) { admin.getWorkflowInstance(id) }
        val again = assertThrows(WebApplicationException::class.java) { admin.deleteWorkflowInstance(id) }
        assertEquals(500, again.response.status)
        assertEquals("Workflow not found: $id", errorMessage(again))
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun resetErrorPutsAFailedWorkflowBackToRunningAndItCompletes() {
        start()
        env.backend.takeDown("charge")
        val id = env.newId("failed")
        env.start(PipelineWorkflow::class.java, id).run("reserve,charge")
        env.awaitStatus(id, WorkflowInstance.Status.ERROR)
        val completed = startCompleted()
        env.backend.bringUp("charge")

        val body = json(admin.resetWorkflowFromError(id))

        assertEquals(id, body["instance"]["workflow_id"].asText(), body.toString())
        assertEquals("RUNNING", body["instance"]["status"].asText(), body.toString())
        env.awaitStatus(id, WorkflowInstance.Status.COMPLETED)
        assertEquals(1, env.backend.calls("reserve"))
        assertEquals(2, env.backend.calls("charge"))

        val notInError = assertThrows(WebApplicationException::class.java) { admin.resetWorkflowFromError(completed) }
        assertEquals(500, notInError.response.status)
        assertEquals("Workflow not found or not in error state", errorMessage(notInError))
        assertEquals(WorkflowInstance.Status.COMPLETED, env.status(completed))
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aFailedPersistedSignalIsListedAndReplayingItAdvancesTheWorkflow() {
        start()
        val id = startWaiting()
        val workflow = env.handle(ApprovalWorkflow::class.java, id)
        // The approval arrives before the review and is refused. It was persisted first, so the
        // refusal is on record.
        assertThrows(RuntimeException::class.java) { workflow.approve() }
        assertEquals(WorkflowInstance.Status.WAITING, env.status(id))

        val listed = json(admin.getPersistedSignals(id))["signals"]
        assertEquals(1, listed.size(), listed.toString())
        val signal = listed[0]
        assertEquals(id, signal["workflow_id"].asText(), signal.toString())
        assertEquals("approve", signal["signal_method"].asText(), signal.toString())
        assertEquals("FAILED", signal["status"].asText(), signal.toString())
        assertTrue(signal["error"].asText().contains("has not been reviewed"), signal.toString())
        assertTrue(signal["created_at"].isTextual && signal["updated_at"].isTextual, signal.toString())
        val signalId = signal["id"].asLong()

        // The review happens, which is not persisted, and the operator replays the refused approval.
        workflow.markReviewed()
        val replayed = json(admin.replayPersistedSignal(id, signalId))

        assertEquals(signalId, replayed["id"].asLong(), replayed.toString())
        assertEquals("EXECUTED", replayed["status"].asText(), replayed.toString())
        val completed = env.awaitStatus(id, WorkflowInstance.Status.COMPLETED)
        assertEquals("approved", completed.flattenResult()!!.ok)
        val stored = env.store.getPersistedSignals(id).toJavaList()
        assertEquals(listOf(signalId), stored.map { it.id }, "the replay reused the row of the failed signal")
        assertEquals(PersistedSignal.Status.EXECUTED, stored.single().status)
        assertEquals(1, json(admin.getPersistedSignals(id))["signals"].size())

        val unknownSignal = assertThrows(WebApplicationException::class.java) { admin.replayPersistedSignal(id, signalId + 1000) }
        assertEquals(500, unknownSignal.response.status)
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun rewindByCheckpointNameRunsTheWorkflowAgainFromThatCheckpoint() {
        start()
        env.backend.takeDown("charge")
        val id = env.newId("failed")
        env.start(NamedStepsWorkflow::class.java, id).run()
        val failed = env.awaitStatus(id, WorkflowInstance.Status.ERROR)

        val noSuchName = assertThrows(WebApplicationException::class.java) { admin.rewindWorkflow(id, null, null, null, "no-such-step") }
        assertEquals(400, noSuchName.response.status)
        assertEquals("No matching checkpoint to rewind to for workflow $id", errorMessage(noSuchName))
        val noPivot = assertThrows(WebApplicationException::class.java) { admin.rewindWorkflow(id, null, null, null, null) }
        assertEquals(400, noPivot.response.status)
        assertEquals(failed.version, env.store.getWorkflow(id).get().version, "a refused rewind changes nothing")

        env.backend.bringUp("charge")
        val body = json(admin.rewindWorkflow(id, null, null, null, "charge-step"))

        assertEquals(id, body["instance"]["workflow_id"].asText(), body.toString())
        assertEquals("RUNNING", body["instance"]["status"].asText(), body.toString())
        val completed = env.awaitStatus(id, WorkflowInstance.Status.COMPLETED)
        assertEquals("reserve|charge", completed.flattenResult()!!.ok)
        assertEquals(1, env.backend.calls("reserve"), "the checkpoint before the pivot was replayed")
        assertEquals(2, env.backend.calls("charge"))
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun rewindByActionAndIterationRunsTheWorkflowAgainFromThatCall() {
        start()
        val id = env.newId("completed")
        env.start(PipelineWorkflow::class.java, id).run("reserve,charge,ship")
        env.awaitStatus(id, WorkflowInstance.Status.COMPLETED)
        val actionClass = StepActions::class.java.name

        val noSuchCall = assertThrows(WebApplicationException::class.java) { admin.rewindWorkflow(id, actionClass, "step", 9L, null) }
        assertEquals(400, noSuchCall.response.status)
        val incomplete = assertThrows(WebApplicationException::class.java) { admin.rewindWorkflow(id, actionClass, "step", null, null) }
        assertEquals(400, incomplete.response.status)

        val body = json(admin.rewindWorkflow(id, actionClass, "step", 1L, null))

        assertEquals("RUNNING", body["instance"]["status"].asText(), body.toString())
        env.awaitStatus(id, WorkflowInstance.Status.COMPLETED)
        assertEquals(1, env.backend.calls("reserve"), "the call before the pivot was replayed")
        assertEquals(2, env.backend.calls("charge"), "the pivot call ran again")
        assertEquals(2, env.backend.calls("ship"), "so did the call after it")
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun searchFiltersByStatusAndPagesWithACursor() {
        start()
        val completed = (1..5).map { startCompleted() }.toSet()
        val waiting = (1..2).map { startWaiting() }.toSet()

        val pages = ArrayList<List<String>>()
        var cursor: String? = null
        do {
            val page = json(admin.searchWorkflows(null, listOf("COMPLETED"), null, null, null, 2, cursor))
            assertTrue(page["workflows"].all { it["status"].asText() == "COMPLETED" }, page.toString())
            pages.add(page["workflows"].map { it["workflow_id"].asText() })
            cursor = if (page["next_cursor"].isNull) null else page["next_cursor"].asText()
        } while (cursor != null)

        assertEquals(listOf(2, 2, 1), pages.map { it.size }, "five workflows in pages of two")
        assertEquals(5, pages.flatten().distinct().size, "no workflow is on two pages")
        assertEquals(completed, pages.flatten().toSet())

        val waitingOnly =
            json(admin.searchWorkflows(listOf("${ApprovalWorkflow::class.java.name}::run"), listOf("WAITING"), null, null, null, 50, null))
        assertEquals(waiting, waitingOnly["workflows"].map { it["workflow_id"].asText() }.toSet())
        assertTrue(waitingOnly["next_cursor"].isNull, waitingOnly.toString())
        val both = json(admin.searchWorkflows(null, listOf("COMPLETED", "WAITING"), null, null, null, 50, null))
        assertEquals(completed + waiting, both["workflows"].map { it["workflow_id"].asText() }.toSet())
        val none = json(admin.searchWorkflows(null, listOf("TIMEOUT"), null, null, null, 50, null))
        assertEquals(0, none["workflows"].size())

        val badStatus = assertThrows(WebApplicationException::class.java) { admin.searchWorkflows(null, listOf("DONE"), null, null, null, 50, null) }
        assertEquals(400, badStatus.response.status)
        val badCursor = assertThrows(WebApplicationException::class.java) { admin.searchWorkflows(null, null, null, null, null, 50, "not-a-cursor") }
        assertEquals(400, badCursor.response.status)
    }

    private fun startWaiting(): String {
        val id = env.newId("waiting")
        env.start(ApprovalWorkflow::class.java, id).run()
        env.awaitStatus(id, WorkflowInstance.Status.WAITING)
        return id
    }

    private fun startCompleted(): String {
        val id = env.newId("completed")
        env.start(PipelineWorkflow::class.java, id).run("audit")
        env.awaitStatus(id, WorkflowInstance.Status.COMPLETED)
        return id
    }

    private fun startParked(): String {
        val id = env.newId("parked")
        env.start(ParkingWorkflow::class.java, id).run()
        env.awaitStatus(id, WorkflowInstance.Status.RETRIES_EXHAUSTED)
        return id
    }

    /** Starts [count] workflows during a store outage and waits until the task of each is dead-lettered. */
    private fun deadLetter(count: Int): List<String> {
        env.outageStore.outage = true
        val ids = (1..count).map { env.newId("order") }
        ids.forEach { env.start(PipelineWorkflow::class.java, it).run("reserve,charge") }
        ids.forEach { id -> env.await("the task of $id is dead-lettered") { env.task(id)?.status == Task.Status.FAILED } }
        return ids
    }

    private fun json(response: Response): JsonNode {
        assertEquals(200, response.status)
        return mapper.readTree(response.entity as String)
    }

    private fun errorMessage(error: WebApplicationException): String = mapper.readTree(error.response.entity as String)["message"].asText()

    private companion object {
        const val MAX_RETRIES = 2
    }
}
