package com.airbnb.skipper.integtest

import com.airbnb.skipper.Actions
import com.airbnb.skipper.Execute
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.WorkflowMethod
import com.airbnb.skipper.internal.scheduler.Task
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

/**
 * Two runtimes that are up at the same time on one database.
 *
 * 1. With the same tenant they share the queue: every workflow is finished, by one of them, and no
 *    step runs twice.
 * 2. With different tenants they do not see each other's workflows at all.
 */
@Execution(ExecutionMode.SAME_THREAD)
class TwoRuntimesOneDatabaseTest {
    @TempDir
    lateinit var directory: Path

    private lateinit var runtimes: SharedDatabaseRuntimes
    private lateinit var batchId: String
    private lateinit var batch: Batch

    @BeforeEach
    fun setUp() {
        runtimes = SharedDatabaseRuntimes(directory)
        batchId = UUID.randomUUID().toString()
        batch = Batch().also { batches[batchId] = it }
    }

    @AfterEach
    fun tearDown() {
        batch.bothRuntimesAreWorking.countDown()
        runtimes.shutDown()
        batches.remove(batchId)
    }

    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    fun twoRuntimesShareABatchOfWorkflowsAndRunEveryStepExactlyOnce() {
        // Each runtime runs at most five workflows at a time, and a step holds its place until both
        // runtimes have started one (see Batch). So neither runtime can drain the queue alone before
        // the other has fetched, and both are certain to take part.
        batch.holdStepsUntilBothRuntimesWork = true
        val a = runtimes.runtime("A") { it.schedulerMaxConcurrentTasks = 5 }
        val b = runtimes.runtime("B") { it.schedulerMaxConcurrentTasks = 5 }
        a.startScheduler()
        b.startScheduler()

        val workflowIds = (1..WORKFLOWS).map { "$batchId/$it" }
        workflowIds.forEachIndexed { index, id ->
            val startedThrough = if (index % 2 == 0) a else b
            startedThrough.start(ParcelWorkflow::class.java, "run", id)
        }

        a.helper(workflowIds.first()).waitForCondition(
            { workflowIds.all { a.statusOf(it) == WorkflowInstance.Status.COMPLETED } && a.scheduler.realSize() == 0L },
            maxAttempts = 900,
            sleepTimeMs = 100,
        )

        val expectedSteps = workflowIds.flatMap { listOf("$it weigh", "$it label") }.toSet()
        assertEquals(expectedSteps, batch.runsPerStep.keys, "every step of every workflow ran")
        val notExactlyOnce = batch.runsPerStep.mapValues { it.value.get() }.filterValues { it != 1 }
        assertEquals(emptyMap<String, Int>(), notExactlyOnce, "steps that did not run exactly once")
        for (id in workflowIds) {
            val result = resultOf(b.store.getWorkflow(id).get()) as String
            assertTrue(result.matches(Regex("weighed on [AB], labelled on [AB]")), "result of $id was '$result'")
        }
        assertEquals(setOf("A", "B"), batch.runtimesThatWorked, "both runtimes should have taken work")
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aWorkflowOfOneTenantIsInvisibleToARuntimeOfAnotherTenantOnTheSameDatabase() {
        val a = runtimes.runtime("A", tenant = "tenant-a-" + UUID.randomUUID())
        val b = runtimes.runtime("B", tenant = "tenant-b-" + UUID.randomUUID())
        b.startScheduler()

        // A's scheduler is not running, so the only scheduler that could pick this up is B's.
        val workflowOfA = "$batchId/of-a"
        a.start(ParcelWorkflow::class.java, "run", workflowOfA)

        // B then runs a workflow of its own to completion. B fetched that one after A's workflow was
        // already in the table and due, so had A's been visible to B it would have been fetched too.
        val workflowOfB = "$batchId/of-b"
        b.start(ParcelWorkflow::class.java, "run", workflowOfB)
        b.helper(workflowOfB).waitForWorkflowToReachStatus(WorkflowInstance.Status.COMPLETED)

        assertEquals(setOf("$workflowOfB weigh", "$workflowOfB label"), batch.runsPerStep.keys, "only B's own workflow ran")
        assertTrue(b.store.getWorkflow(workflowOfA).isEmpty, "B's store must not return A's workflow")
        assertTrue(b.scheduler.getTask<Any>(workflowOfA).isEmpty, "B's scheduler must not return A's task")
        assertTrue(a.store.getWorkflow(workflowOfB).isEmpty, "A's store must not return B's workflow")
        val taskOfA = a.scheduler.getTask<Any>(workflowOfA).get()
        assertEquals(Task.Status.PENDING, taskOfA.status, "nobody leased A's task")
        assertEquals(0, taskOfA.retryCount, "nobody fetched A's task")
        assertEquals(WorkflowInstance.Status.RUNNING, a.statusOf(workflowOfA))

        // The workflow was runnable all along: A's own scheduler finishes it.
        a.startScheduler()
        val finished = a.helper(workflowOfA).waitForWorkflowToReachStatus(WorkflowInstance.Status.COMPLETED)
        assertEquals("weighed on A, labelled on A", resultOf(finished))
    }

    open class ParcelWorkflow : Workflow() {
        private val steps = actions(ParcelSteps::class.java)

        @WorkflowMethod
        open fun run(id: String): String {
            val weighed = steps.weigh(id)
            val labelled = steps.label(id)
            return "$weighed, $labelled"
        }
    }

    open class ParcelSteps : Actions() {
        @Inject
        private lateinit var runtimeName: RuntimeName

        @Execute
        open fun weigh(id: String): String {
            batchOf(id).stepRan("$id weigh", runtimeName.value)
            return "weighed on ${runtimeName.value}"
        }

        @Execute
        open fun label(id: String): String {
            batchOf(id).stepRan("$id label", runtimeName.value)
            return "labelled on ${runtimeName.value}"
        }
    }

    /** What ran for the workflows of one test, so runs left over from another test cannot touch it. */
    class Batch {
        val runsPerStep = ConcurrentHashMap<String, AtomicInteger>()
        val runtimesThatWorked: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val bothRuntimesAreWorking = CountDownLatch(1)

        @Volatile var holdStepsUntilBothRuntimesWork = false

        fun stepRan(
            step: String,
            runtime: String,
        ) {
            runsPerStep.computeIfAbsent(step) { AtomicInteger() }.incrementAndGet()
            runtimesThatWorked.add(runtime)
            if (runtimesThatWorked.size == 2) {
                bothRuntimesAreWorking.countDown()
            }
            if (holdStepsUntilBothRuntimesWork) {
                // Bounded, so if the other runtime never shows up the test fails on its assertion
                // about both runtimes instead of hanging here.
                bothRuntimesAreWorking.await(30, TimeUnit.SECONDS)
            }
        }
    }

    private companion object {
        const val WORKFLOWS = 30
        val batches = ConcurrentHashMap<String, Batch>()

        /** Workflow ids are `<batch id>/<name>`. */
        fun batchOf(workflowId: String): Batch = batches.getValue(workflowId.substringBefore('/'))
    }
}
