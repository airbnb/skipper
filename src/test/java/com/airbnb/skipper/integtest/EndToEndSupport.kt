package com.airbnb.skipper.integtest

import com.airbnb.skipper.ComponentFactory
import com.airbnb.skipper.FeatureGate
import com.airbnb.skipper.IWorkflowFactory
import com.airbnb.skipper.InMemoryFeatureGate
import com.airbnb.skipper.SkipperError
import com.airbnb.skipper.WorkflowCallbackHandler
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.api.WorkflowInstanceView
import com.airbnb.skipper.internal.SkipperEngine
import com.airbnb.skipper.internal.scheduler.Scheduler
import com.airbnb.skipper.internal.storage.WorkflowStore
import com.airbnb.skipper.testutils.MutableClock
import com.airbnb.skipper.testutils.TestHelper
import com.airbnb.skipper.testutils.TestRuntime
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A real runtime for end-to-end tests: SQLite store and scheduler, the scheduler threads running,
 * and the feature gates a host gets when it configures nothing.
 *
 * [TestRuntime] installs a mock gate that answers false for every key. That is not what ships, so
 * it is replaced here with [InMemoryFeatureGate], which answers each key's declared default.
 * [gateOverrides] flips individual keys for the scenarios that need a non-default gate.
 *
 * The clock ticks with real time and can be jumped ahead, so timers and execution timeouts come
 * due when the test says so instead of after a sleep.
 */
class EndToEndRuntime(
    gateOverrides: Map<FeatureGate.Keys, Boolean> = emptyMap(),
    customize: (TestRuntime) -> Unit = {},
) {
    val clock = MutableClock(Clock.systemUTC())
    val deps = TestRuntime()

    init {
        deps.config.featureGate = ComponentFactory { InMemoryFeatureGate(gateOverrides) }
        deps.setClock(clock)
        customize(deps)
    }

    val engine: SkipperEngine get() = deps.skipperEngine
    val scheduler: Scheduler get() = deps.scheduler
    val store: WorkflowStore get() = deps.workflowStore
    val workflowFactory: IWorkflowFactory get() = deps.workflowFactory

    fun start() = deps.schedulerManager.start()

    fun stop() = deps.schedulerManager.forceStop()

    fun helper(workflowId: String) = TestHelper(engine, scheduler, workflowId)

    fun status(workflowId: String): WorkflowInstance.Status = store.getWorkflow(workflowId).get().status

    /**
     * Waits until the scheduler has nothing left to do for [workflowId]: no workflow task, no
     * compensation task, and no task of any kind still held by this process. Assertions that
     * something did not happen are only meaningful after this.
     */
    fun awaitQuiet(workflowId: String) {
        helper(workflowId).waitForCondition {
            scheduler.getTask<Any>(workflowId).isEmpty &&
                scheduler.getTask<Any>(SkipperEngine.compensationTaskId(workflowId)).isEmpty &&
                deps.schedulerExecutionQueue.admittedCount == 0
        }
    }
}

/** An ordered, thread-safe record of what actions and compensations ran. */
class Journal {
    private val entries = CopyOnWriteArrayList<String>()

    fun add(entry: String) {
        entries.add(entry)
    }

    fun all(): List<String> = entries.toList()

    fun count(entry: String): Int = entries.count { it == entry }
}

/** Lets a test hold an action in the middle of its run and release it later. */
class Gate {
    val reached = CountDownLatch(1)
    private val release = CountDownLatch(1)

    /** Called by the action: reports that it is running, then blocks until the test opens the gate. */
    fun pass() {
        reached.countDown()
        check(release.await(60, TimeUnit.SECONDS)) { "the test never opened the gate" }
    }

    fun awaitReached() {
        check(reached.await(30, TimeUnit.SECONDS)) { "the action never reached the gate" }
    }

    fun open() = release.countDown()
}

/**
 * A callback handler that records every call, and can be told to throw on the next calls of one
 * callback. It leaves [onRetriesExhausted] at the interface default, which throws.
 */
open class BasicRecordingCallbackHandler : WorkflowCallbackHandler {
    data class Call(
        val callback: String,
        val workflowId: String,
        val error: Throwable? = null,
        val reason: String? = null,
    )

    private val calls = CopyOnWriteArrayList<Call>()
    private val failuresLeft = ConcurrentHashMap<String, AtomicInteger>()

    /** Makes the next [times] calls of [callback] throw after being recorded. */
    fun failNext(
        callback: String,
        times: Int = 1,
    ) {
        failuresLeft[callback] = AtomicInteger(times)
    }

    fun calls(): List<Call> = calls.toList()

    fun callbacks(): List<String> = calls.map { it.callback }

    fun count(callback: String): Int = calls.count { it.callback == callback }

    protected fun record(
        callback: String,
        workflowInstance: WorkflowInstanceView,
        error: Throwable? = null,
        reason: String? = null,
    ) {
        calls.add(Call(callback, workflowInstance.id, error, reason))
        val left = failuresLeft[callback]
        if (left != null && left.getAndDecrement() > 0) {
            throw IllegalStateException("$callback failed on purpose")
        }
    }

    override fun onSuccess(workflowInstance: WorkflowInstanceView) = record("onSuccess", workflowInstance)

    override fun onNonRetryableError(
        workflowInstance: WorkflowInstanceView,
        error: Throwable?,
    ) = record("onNonRetryableError", workflowInstance, error)

    override fun onWorkflowInWaitingStatus(workflowInstance: WorkflowInstanceView) = record("onWorkflowInWaitingStatus", workflowInstance)

    override fun onWorkflowTimeout(workflowInstance: WorkflowInstanceView) = record("onWorkflowTimeout", workflowInstance)

    override fun onRetryableError(
        workflowInstance: WorkflowInstanceView,
        error: Throwable?,
    ) = record("onRetryableError", workflowInstance, error)

    override fun onCompensationCompleted(workflowInstance: WorkflowInstanceView) = record("onCompensationCompleted", workflowInstance)

    override fun onCompensationError(
        workflowInstance: WorkflowInstanceView,
        error: SkipperError?,
    ) = record("onCompensationError", workflowInstance, error)

    override fun onCancelled(
        workflowInstance: WorkflowInstanceView,
        reason: String,
    ) = record("onCancelled", workflowInstance, reason = reason)
}

/** A [BasicRecordingCallbackHandler] that also implements [onRetriesExhausted]. */
open class RecordingCallbackHandler : BasicRecordingCallbackHandler() {
    override fun onRetriesExhausted(
        workflowInstance: WorkflowInstanceView,
        lastError: Throwable?,
    ) = record("onRetriesExhausted", workflowInstance, lastError)
}
