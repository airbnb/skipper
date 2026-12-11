package com.airbnb.skipper.integtest

import com.airbnb.skipper.Actions
import com.airbnb.skipper.Compensate
import com.airbnb.skipper.ComponentFactory
import com.airbnb.skipper.Execute
import com.airbnb.skipper.FixedRetryStrategy
import com.airbnb.skipper.InMemoryFeatureGate
import com.airbnb.skipper.NonRetryableError
import com.airbnb.skipper.PersistentRetryStrategy
import com.airbnb.skipper.RetryableError
import com.airbnb.skipper.SignalMethod
import com.airbnb.skipper.StateField
import com.airbnb.skipper.Timer
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.WorkflowMethod
import com.airbnb.skipper.WorkflowOptions
import com.airbnb.skipper.factory.SkipperRuntime
import com.airbnb.skipper.internal.api.ActionCheckpoint
import com.airbnb.skipper.internal.scheduler.Task
import com.airbnb.skipper.internal.storage.WorkflowStore
import com.airbnb.skipper.internal.storage.sqlite.SqliteWorkflowStore
import com.airbnb.skipper.named
import com.airbnb.skipper.testutils.MutableClock
import com.airbnb.skipper.testutils.TestHelper
import com.airbnb.skipper.testutils.TestRuntime
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject

/**
 * Shared harness for the end-to-end tests of the operator and recovery tooling
 * (`WorkflowsService` and the admin resource).
 *
 * Every test builds its own [OperatorTestEnv]: a real runtime on its own in-memory database, with
 * the scheduler running and the default feature gates. Workflows are driven into the state a tool
 * exists for by making the [Backend] their actions call fail, or by making the store fail, and
 * never by writing rows by hand.
 */
class OperatorTestEnv(
    customize: (TestRuntime) -> Unit = {},
) : AutoCloseable {
    /** The service the workflow actions call. Each environment has its own. */
    val backend = Backend()

    /** Wall-clock time that the test can also jump forward, to make timers come due. */
    val clock = MutableClock(Clock.systemUTC())

    /** The switch on the store every component of the runtime uses. Tests turn its outage on and off. */
    lateinit var outageStore: OutageStore
        private set

    val runtime: SkipperRuntime

    init {
        val deps = TestRuntime()
        // TestRuntime installs a mock gate that answers false for every key. These tests are about
        // what an operator sees on a default installation, so they run with the real default gate.
        deps.config.featureGate = ComponentFactory { InMemoryFeatureGate() }
        deps.config.workflowStore =
            ComponentFactory { config ->
                OutageStore(SqliteWorkflowStore.Factory().create(config)).also { outageStore = it }.store
            }
        deps.clock = clock
        deps.addBinding(Backend::class.java, backend)
        customize(deps)
        runtime = deps.runtime
        runtime.skipperSchedulerManager.get().start()
    }

    val store: WorkflowStore get() = runtime.workflowStore.get()
    val scheduler get() = runtime.scheduler.get()
    val engine get() = runtime.skipperEngine.get()
    val workflowsService get() = runtime.workflowsService.get()
    val workflowFactory get() = runtime.workflowFactory.get()

    fun newId(prefix: String): String = "$prefix-${UUID.randomUUID()}"

    fun helper(workflowId: String) = TestHelper(engine, scheduler, workflowId)

    /** Starts a workflow the way a client does when it does not wait for the result. */
    fun <T : Workflow> start(
        workflowClass: Class<T>,
        workflowId: String,
        options: WorkflowOptions? = null,
    ): T {
        val builder = workflowFactory.builder(workflowClass, workflowId).runAsync()
        if (options != null) builder.workflowOptions(options)
        return builder.build()
    }

    /** A handle on an existing workflow, for sending it signals. */
    fun <T : Workflow> handle(
        workflowClass: Class<T>,
        workflowId: String,
    ): T = workflowFactory.invoke(workflowClass, workflowId)

    fun status(workflowId: String): WorkflowInstance.Status = store.getWorkflow(workflowId).get().status

    /** Waits until the workflow is stored with [status] and its workflow task has left the scheduler. */
    fun awaitStatus(
        workflowId: String,
        status: WorkflowInstance.Status,
    ): WorkflowInstance = helper(workflowId).waitForWorkflowToReachStatus(setOf(status), AWAIT_ATTEMPTS, AWAIT_SLEEP_MS)

    fun await(
        what: String,
        condition: () -> Boolean,
    ) {
        try {
            helper("unused").waitForCondition(condition, AWAIT_ATTEMPTS, AWAIT_SLEEP_MS)
        } catch (e: AssertionError) {
            throw AssertionError("timed out waiting until $what", e)
        }
    }

    fun checkpoints(workflowId: String): List<ActionCheckpoint> = store.getActionCheckpoints(workflowId).toJavaList()

    fun timers(workflowId: String): List<Timer> = store.getTimers(workflowId).toJavaList()

    fun task(taskId: String): Task<Any>? = scheduler.getTask<Any>(taskId).orNull

    /**
     * Runs one more workflow from start to finish. When it has completed, the scheduler has fetched
     * and handled work that became ready after the caller's last step, so a workflow that was going
     * to be picked up by then would have been.
     */
    fun runCanaryToCompletion() {
        val id = newId("canary")
        start(PipelineWorkflow::class.java, id).run("canary")
        awaitStatus(id, WorkflowInstance.Status.COMPLETED)
    }

    override fun close() {
        backend.releaseAll()
        runtime.skipperSchedulerManager.get().forceStop()
    }

    companion object {
        private const val AWAIT_ATTEMPTS = 600
        private const val AWAIT_SLEEP_MS = 50L

        fun timeoutTaskId(workflowId: String) = "$workflowId:timeout"

        fun compensationTaskId(workflowId: String) = "$workflowId-compensation"
    }
}

/**
 * The downstream service the workflow actions call. A test takes a step down to make the action
 * that calls it fail, brings it back up to model the incident being over, and reads how many times
 * each step was called to tell a replayed action from a re-run one.
 */
class Backend {
    private val down = ConcurrentHashMap.newKeySet<String>()
    private val calls = ConcurrentHashMap<String, AtomicInteger>()
    private val held = ConcurrentHashMap<String, CountDownLatch>()
    private val reached = ConcurrentHashMap<String, CountDownLatch>()

    fun takeDown(step: String) {
        down.add(step)
    }

    fun bringUp(step: String) {
        down.remove(step)
    }

    fun calls(step: String): Int = calls[step]?.get() ?: 0

    /** Makes calls to [step] block until [release] is called for it. */
    fun hold(step: String) {
        held[step] = CountDownLatch(1)
        reached[step] = CountDownLatch(1)
    }

    /** Waits until a call to a held [step] has started and is blocked. */
    fun awaitHeld(
        step: String,
        timeout: Duration,
    ): Boolean = reached.getValue(step).await(timeout.toMillis(), TimeUnit.MILLISECONDS)

    fun release(step: String) {
        held[step]?.countDown()
    }

    fun releaseAll() = held.values.forEach { it.countDown() }

    fun call(
        step: String,
        failure: (String) -> RuntimeException,
    ): String {
        calls.computeIfAbsent(step) { AtomicInteger() }.incrementAndGet()
        held[step]?.let { latch ->
            reached.getValue(step).countDown()
            check(latch.await(HOLD_LIMIT_SECONDS, TimeUnit.SECONDS)) { "the test never released $step" }
        }
        if (down.contains(step)) throw failure("$step is down")
        return step
    }

    private companion object {
        const val HOLD_LIMIT_SECONDS = 120L
    }
}

/**
 * Puts a real store behind a switch: while [outage] is on, saving the outcome of a workflow
 * execution fails, which is what a database that cannot be written to does. Every other call, and
 * every call while the switch is off, goes to the real store unchanged. The task handler treats
 * the failure as unexpected and has the scheduler retry the task, which is the path that ends in
 * the dead-letter queue.
 */
class OutageStore(
    private val delegate: WorkflowStore,
) {
    @Volatile var outage = false

    val failedWrites = AtomicInteger()

    /**
     * The store to hand to the runtime. It forwards by reflection rather than by Kotlin interface
     * delegation, which would leave out the methods the store interface declares with a default
     * body and so replace the real implementation of those.
     */
    val store: WorkflowStore =
        Proxy.newProxyInstance(WorkflowStore::class.java.classLoader, arrayOf(WorkflowStore::class.java)) { _, method, args ->
            if (outage && method.name == SAVE_EXECUTION_OUTCOME) {
                failedWrites.incrementAndGet()
                throw IllegalStateException("injected store outage while saving the outcome of an execution")
            }
            try {
                method.invoke(delegate, *(args ?: emptyArray()))
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        } as WorkflowStore

    private companion object {
        const val SAVE_EXECUTION_OUTCOME = "updateWorkflowAndStoreCheckpointsAndTimers"
    }
}

open class StepActions : Actions() {
    @Inject
    lateinit var backend: Backend

    /** One retry, then the workflow is parked as RETRIES_EXHAUSTED for an operator to re-execute. */
    val parkWhenExhausted = PersistentRetryStrategy.of(FixedRetryStrategy(Duration.ZERO, 1))

    /** Fails for good while the step is down: the workflow ends in ERROR. */
    @Execute
    open fun step(name: String): String = backend.call(name) { NonRetryableError(it) }

    /** Fails with a retryable error while the step is down: the workflow ends up parked. */
    @Execute(retryStrategy = "parkWhenExhausted")
    open fun parkingStep(name: String): String = backend.call(name) { RetryableError(it) }

    /** A step that can be undone, so a workflow that fails after it is compensated. */
    @Execute
    open fun undoableStep(name: String): String = backend.call(name) { NonRetryableError(it) }

    @Compensate(forExecute = "undoableStep")
    open fun undoStep(
        name: String,
        result: String,
    ) {
        backend.call("undo-$name") { NonRetryableError(it) }
    }
}

/** Runs the comma-separated steps in order, each a positional checkpoint of the same action method. */
open class PipelineWorkflow : Workflow() {
    private val actions = actions(StepActions::class.java)

    @WorkflowMethod
    open fun run(steps: String): CompletableFuture<String> =
        CompletableFuture.completedFuture(steps.split(",").joinToString("|") { actions.step(it) })
}

/** Runs "reserve" then "charge", each under a checkpoint name. */
open class NamedStepsWorkflow : Workflow() {
    private val actions = actions(StepActions::class.java)

    @WorkflowMethod
    open fun run(): CompletableFuture<String> {
        val reserved = actions.named("reserve-step").step("reserve")
        val charged = actions.named("charge-step").step("charge")
        return CompletableFuture.completedFuture("$reserved|$charged")
    }
}

/** Runs "reserve" under a checkpoint name, then "charge" and "ship" as positional calls of the same action method. */
open class MixedStepsWorkflow : Workflow() {
    private val actions = actions(StepActions::class.java)

    @WorkflowMethod
    open fun run(): CompletableFuture<String> {
        val reserved = actions.named("reserve-step").step("reserve")
        val charged = actions.step("charge")
        val shipped = actions.step("ship")
        return CompletableFuture.completedFuture("$reserved|$charged|$shipped")
    }
}

/** Runs "reserve", then "ship" with the retry strategy that parks the workflow when it is exhausted. */
open class ParkingWorkflow : Workflow() {
    private val actions = actions(StepActions::class.java)

    @WorkflowMethod
    open fun run(): CompletableFuture<String> {
        val reserved = actions.step("reserve")
        val shipped = actions.parkingStep("ship")
        return CompletableFuture.completedFuture("$reserved|$shipped")
    }
}

/** Runs an undoable "reserve" and then "charge", so a failed charge leaves a reservation to undo. */
open class CompensatedWorkflow : Workflow() {
    private val actions = actions(StepActions::class.java)

    @WorkflowMethod
    open fun run(): CompletableFuture<String> {
        val reserved = actions.undoableStep("reserve")
        val charged = actions.step("charge")
        return CompletableFuture.completedFuture("$reserved|$charged")
    }
}

/**
 * Runs "before-wait", waits to be approved for up to [WAIT], then runs "after-wait".
 *
 * The persisted `approve` signal is refused until the request has been reviewed, which gives the
 * tests a persisted signal that fails first and succeeds when replayed.
 */
open class ApprovalWorkflow : Workflow() {
    private val actions = actions(StepActions::class.java)

    @StateField var reviewed = false

    @StateField var approved = false

    @WorkflowMethod
    open fun run(): CompletableFuture<String> {
        actions.step("before-wait")
        val approvedInTime = waitUntil({ approved }, WAIT)
        actions.step("after-wait")
        return CompletableFuture.completedFuture(if (approvedInTime) "approved" else "timed out")
    }

    @SignalMethod
    open fun markReviewed() {
        reviewed = true
    }

    @SignalMethod(persist = true)
    open fun approve() {
        check(reviewed) { "cannot approve a request that has not been reviewed" }
        approved = true
    }

    companion object {
        val WAIT: Duration = Duration.ofHours(1)
    }
}
