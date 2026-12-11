package com.airbnb.skipper.integtest

import com.airbnb.skipper.Actions
import com.airbnb.skipper.CheckpointMode
import com.airbnb.skipper.Compensate
import com.airbnb.skipper.ComponentFactory
import com.airbnb.skipper.Execute
import com.airbnb.skipper.FeatureGate
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.WorkflowMethod
import com.airbnb.skipper.integtest.LostSignalOnHonoredLeaseTest.PausingScheduler
import com.airbnb.skipper.internal.SkipperEngine
import com.airbnb.skipper.internal.SkipperSchedulerManager
import com.airbnb.skipper.internal.api.RunRequest
import com.airbnb.skipper.internal.scheduler.sqlite.SqliteScheduler
import com.airbnb.skipper.internal.storage.WorkflowStore
import com.airbnb.skipper.testutils.TestHelper
import com.airbnb.skipper.testutils.TestRequestContext
import com.airbnb.skipper.testutils.TestRuntime
import com.airbnb.skipper.util.ExtraRequestData
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.whenever

/**
 * With `BUMP_TASK_VERSION_ON_HONORED_LEASE` on, a cancel that lands after a run wrote WAITING but
 * before it removed its task is compensated right after the run ends. With the gate off, the cancel
 * waits for the workflow's next timer. With the gate on, a cancel also makes the task run once more,
 * and that run starts no action, even while compensation is still pending.
 */
@Execution(ExecutionMode.SAME_THREAD)
class CancelAtRunEndTest {
    open class ReserveActions : Actions() {
        @Execute
        open fun reserve(item: String): String = "reserved $item"

        @Compensate(forExecute = "reserve", checkpointMode = CheckpointMode.EVENTUAL_CHECKPOINT)
        open fun release(
            item: String,
            result: String,
        ) {
            check(compensationGo.await(30, TimeUnit.SECONDS)) { "test never let the compensation run" }
            released.incrementAndGet()
        }

        /** Waits until the test lets it finish, so the workflow can be cancelled while it runs. */
        @Execute
        open fun hold(): String {
            holdStarted.countDown()
            check(holdRelease.await(30, TimeUnit.SECONDS)) { "test never let the held action finish" }
            return "held"
        }

        @Execute
        open fun charge(): String {
            charged.incrementAndGet()
            return "charged"
        }

        companion object {
            val released = AtomicInteger()
            val charged = AtomicInteger()

            @Volatile var holdStarted = CountDownLatch(1)

            @Volatile var compensationGo = CountDownLatch(0)

            @Volatile var holdRelease = CountDownLatch(1)
        }
    }

    open class ReserveThenWaitWorkflow : Workflow() {
        private val actions = actions(ReserveActions::class.java)

        @WorkflowMethod(returnType = String::class, compensateOnCancel = true)
        open fun run(): CompletableFuture<String> {
            actions.reserve("seat")
            // Far longer than the test runs, so only a rerun can settle the cancel in time.
            waitUntil({ false }, Duration.ofHours(1))
            return CompletableFuture.completedFuture("done")
        }
    }

    open class ReserveHoldChargeWorkflow : Workflow() {
        private val actions = actions(ReserveActions::class.java)

        @WorkflowMethod(returnType = String::class, compensateOnCancel = true)
        open fun run(): CompletableFuture<String> {
            runs.incrementAndGet()
            actions.reserve("seat")
            actions.hold()
            actions.charge()
            return CompletableFuture.completedFuture("done")
        }

        companion object {
            val runs = AtomicInteger()
        }
    }

    private lateinit var pausing: PausingScheduler
    private lateinit var engine: SkipperEngine
    private lateinit var store: WorkflowStore
    private lateinit var manager: SkipperSchedulerManager
    private val requestContext: Any = TestRequestContext.builder().build()

    private fun start(bumpVersionOnHonoredLease: Boolean) {
        ReserveActions.released.set(0)
        ReserveActions.charged.set(0)
        ReserveActions.holdStarted = CountDownLatch(1)
        ReserveActions.compensationGo = CountDownLatch(0)
        ReserveActions.holdRelease = CountDownLatch(1)
        ReserveHoldChargeWorkflow.runs.set(0)
        val deps = TestRuntime()
        deps.config.scheduler =
            ComponentFactory { config ->
                PausingScheduler(SqliteScheduler.Factory().create(config)).also { pausing = it }
            }
        whenever(deps.featureGate.isEnabled(FeatureGate.Keys.INFLIGHT_CANCELLATION_CHECKPOINTS)).thenReturn(true)
        whenever(deps.featureGate.isEnabled(FeatureGate.Keys.BUMP_TASK_VERSION_ON_HONORED_LEASE))
            .thenReturn(bumpVersionOnHonoredLease)
        val runtime = deps.runtime
        engine = runtime.skipperEngine.get()
        store = runtime.workflowStore.get()
        manager = runtime.skipperSchedulerManager.get()
        manager.start()
    }

    @AfterEach
    fun tearDown() {
        ReserveActions.holdRelease.countDown()
        ReserveActions.compensationGo.countDown()
        if (::pausing.isInitialized) pausing.proceed.countDown()
        if (::manager.isInitialized) manager.forceStop()
    }

    private fun startWorkflow(workflowClass: Class<out Workflow>): String {
        val id = "reserve-${System.nanoTime()}"
        engine.startWorkflow(
            RunRequest.builder()
                .workflowId(id)
                .workflowClass(workflowClass)
                .workflowMethod("run")
                .requestContext(requestContext)
                .extraRequestData(ExtraRequestData())
                .runAsync(true)
                .build(),
        )
        return id
    }

    @ParameterizedTest(name = "bump task version on honoured lease = {0}")
    @ValueSource(booleans = [true, false])
    fun aCancelLandingAsTheRunEndsIsCompensatedAtOnceOnlyWithTheBumpGate(bumpEnabled: Boolean) {
        start(bumpEnabled)
        val id = startWorkflow(ReserveThenWaitWorkflow::class.java)
        assertTrue(pausing.removeReached.await(20, TimeUnit.SECONDS), "the run never reached its task removal")
        assertEquals(WorkflowInstance.Status.WAITING, store.getWorkflow(id).get().status)

        engine.cancelWorkflow(id, "cancelled as the run ended")
        pausing.proceed.countDown()

        val helper = TestHelper(engine, pausing, id)
        if (bumpEnabled) {
            helper.waitForWorkflowToReachStatus(setOf(WorkflowInstance.Status.COMPENSATION_COMPLETED))
            assertEquals(1, ReserveActions.released.get())
        } else {
            // Without the bump the run removes the task, and the cancel waits for the hour-long timer.
            helper.waitForCondition { pausing.getTask<Any>(id).isEmpty }
            assertEquals(WorkflowInstance.Status.CANCELLED, store.getWorkflow(id).get().status)
            assertEquals(0, ReserveActions.released.get())
        }
    }

    @Test
    fun theExtraRunAfterACancelTheRunSawStartsNoAction() {
        start(bumpVersionOnHonoredLease = true)
        pausing.proceed.countDown() // this test does not hold the removal
        ReserveActions.compensationGo = CountDownLatch(1) // compensation waits until the next run is over
        val id = startWorkflow(ReserveHoldChargeWorkflow::class.java)
        val helper = TestHelper(engine, pausing, id)
        assertTrue(ReserveActions.holdStarted.await(20, TimeUnit.SECONDS), "the run never reached hold")

        // The run sees the cancel before charge and requests compensation. The cancel's bump makes
        // the run's removal fail, so the task runs again while compensation is pending.
        engine.cancelWorkflow(id, "cancelled while holding")
        ReserveActions.holdRelease.countDown()
        helper.waitForCondition { pausing.workflowRemoves.get() >= 2 && pausing.getTask<Any>(id).isEmpty }
        assertEquals(1, ReserveHoldChargeWorkflow.runs.get(), "the run after the cancel must execute nothing")

        ReserveActions.compensationGo.countDown()
        helper.waitForWorkflowToReachStatus(setOf(WorkflowInstance.Status.COMPENSATION_COMPLETED))
        assertEquals(0, ReserveActions.charged.get())
        assertEquals(1, ReserveActions.released.get())
    }
}
