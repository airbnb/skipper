package com.airbnb.skipper.integtest

import com.airbnb.skipper.Actions
import com.airbnb.skipper.CheckpointMode
import com.airbnb.skipper.Execute
import com.airbnb.skipper.SkipperConfig
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.WorkflowMethod
import com.google.common.util.concurrent.Uninterruptibles
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

/**
 * A workflow whose runtime dies halfway through is finished by another runtime on the same database.
 *
 * Runtime A runs a two-step workflow and dies while the second step is in flight. Runtime B, which
 * was running next to it the whole time, leaves the workflow alone while A is alive and renewing its
 * lease, takes it over once the lease runs out, and finishes it.
 *
 * How the crash is simulated: `forceStop()` ends A's fetch and lease-renewal loops at once, and the
 * step A was running never returns (it ignores the interrupt and stays blocked until the test is
 * over). From the database's point of view that is what a killed process looks like: the task stays
 * leased to A, the instance stays RUNNING, and A never writes again. A step that reacted to the
 * interrupt would instead fail and have A record that failure, which a dead process cannot do.
 */
@Execution(ExecutionMode.SAME_THREAD)
class CrashRecoveryTest {
    @TempDir
    lateinit var directory: Path

    private lateinit var runtimes: SharedDatabaseRuntimes
    private lateinit var a: SharedRuntime
    private lateinit var b: SharedRuntime
    private lateinit var workflowId: String
    private lateinit var probe: Probe

    @BeforeEach
    fun setUp() {
        runtimes = SharedDatabaseRuntimes(directory)
        a = runtimes.runtime("A", customize = ::shortLease)
        b = runtimes.runtime("B", customize = ::shortLease)
        workflowId = "order-${UUID.randomUUID()}"
        probe = Probe().also { probes[workflowId] = it }
    }

    @AfterEach
    fun tearDown() {
        probe.releaseBlockedStep.countDown()
        runtimes.shutDown()
        probes.remove(workflowId)
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aWorkflowWhoseRuntimeCrashesMidwayIsFinishedByAnotherRuntimeWithoutRepeatingItsSavedStep() {
        runUntilTheSecondStepThenCrashA("runSavingTheFirstStepAtOnce")

        val finished = b.helper(workflowId).waitForWorkflowToReachStatus(WorkflowInstance.Status.COMPLETED)

        // The first step's result is the one A saved, so B replayed it rather than running it again.
        assertEquals("reserved on A, charged on B", resultOf(finished))
        assertEquals(listOf("A"), probe.reservedOn, "the saved first step must run exactly once")
        assertEquals(listOf("A", "B"), probe.chargedOn, "the interrupted second step runs again on the survivor")
    }

    /**
     * With the default checkpoint mode a step's result is saved when the run reaches its next
     * durable point, not when the step returns. A crash before that point loses it, so the survivor
     * runs the step again: steps are at-least-once unless they ask to be saved at once.
     */
    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aStepTheCrashedRuntimeHadNotSavedYetRunsAgainOnTheSurvivor() {
        runUntilTheSecondStepThenCrashA("run")

        val finished = b.helper(workflowId).waitForWorkflowToReachStatus(WorkflowInstance.Status.COMPLETED)

        assertEquals("reserved on B, charged on B", resultOf(finished))
        assertEquals(listOf("A", "B"), probe.reservedOn)
        assertEquals(listOf("A", "B"), probe.chargedOn)
    }

    private fun runUntilTheSecondStepThenCrashA(workflowMethod: String) {
        a.startScheduler()
        b.startScheduler()
        // Started in A's memory, so it is A that holds the lease and runs it.
        a.start(OrderWorkflow::class.java, workflowMethod, workflowId, inMemory = true)
        val helper = b.helper(workflowId)
        helper.waitForCondition { probe.chargedOn.size == 1 }

        // While A is alive it keeps renewing the lease, so B must not touch the workflow. Wait until
        // the lease has been pushed a full lease past where it first stood: without renewal it would
        // have run out by now, and B's scheduler has been fetching all along.
        val firstExpiry = b.scheduler.getTask<Any>(workflowId).get().runAfter
        helper.waitForCondition { b.scheduler.getTask<Any>(workflowId).get().runAfter > firstExpiry.plus(LEASE) }
        assertEquals(listOf("A"), probe.chargedOn, "B must leave the workflow alone while A holds the lease")
        assertEquals(WorkflowInstance.Status.RUNNING, b.statusOf(workflowId))

        a.manager.forceStop()
    }

    private fun shortLease(config: SkipperConfig) {
        config.schedulerTaskLeaseDuration = LEASE
        // Renew shortly before the lease runs out rather than on every check.
        config.leaseRenewalGracePeriod = Duration.ofSeconds(1)
    }

    open class OrderWorkflow : Workflow() {
        private val steps = actions(OrderSteps::class.java)

        @WorkflowMethod
        open fun run(id: String): String {
            val reserved = steps.reserve(id)
            val charged = steps.charge(id)
            return "$reserved, $charged"
        }

        @WorkflowMethod
        open fun runSavingTheFirstStepAtOnce(id: String): String {
            val reserved = steps.reserveAndSaveAtOnce(id)
            val charged = steps.charge(id)
            return "$reserved, $charged"
        }
    }

    open class OrderSteps : Actions() {
        @Inject
        private lateinit var runtimeName: RuntimeName

        @Execute
        open fun reserve(id: String): String {
            probes.getValue(id).reservedOn.add(runtimeName.value)
            return "reserved on ${runtimeName.value}"
        }

        @Execute(checkpointMode = CheckpointMode.IMMEDIATE_CHECKPOINT)
        open fun reserveAndSaveAtOnce(id: String): String = reserve(id)

        /** The first run of this step never returns while the test is running; later runs return at once. */
        @Execute
        open fun charge(id: String): String {
            val probe = probes.getValue(id)
            probe.chargedOn.add(runtimeName.value)
            if (probe.chargedOn.size == 1) {
                Uninterruptibles.awaitUninterruptibly(probe.releaseBlockedStep, 90, TimeUnit.SECONDS)
            }
            return "charged on ${runtimeName.value}"
        }
    }

    /** What happened to one workflow's steps, so runs left over from another test cannot touch it. */
    class Probe {
        val reservedOn = CopyOnWriteArrayList<String>()
        val chargedOn = CopyOnWriteArrayList<String>()
        val releaseBlockedStep = CountDownLatch(1)
    }

    private companion object {
        val LEASE: Duration = Duration.ofSeconds(3)
        val probes = ConcurrentHashMap<String, Probe>()
    }
}
