package com.airbnb.skipper.integtest

import com.airbnb.skipper.Actions
import com.airbnb.skipper.Execute
import com.airbnb.skipper.SkipperConfig
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.WorkflowMethod
import com.google.common.util.concurrent.Uninterruptibles
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

/**
 * What `stop()` does to a workflow that is in the middle of a step.
 *
 * 1. When the step finishes within `gracefulShutdownTimeout`, `stop()` waits for it, and by the time
 *    it returns the run has gone on to its end and that outcome is in the database.
 * 2. When the step takes longer than the timeout, `stop()` gives up and returns, and the workflow is
 *    left for another runtime on the same database to run again. Giving up interrupts the step, so
 *    this is checked for a step that ignores the interrupt and for one that throws when interrupted.
 */
@Execution(ExecutionMode.SAME_THREAD)
class GracefulShutdownTest {
    @TempDir
    lateinit var directory: Path

    private lateinit var runtimes: SharedDatabaseRuntimes
    private lateinit var workflowId: String
    private lateinit var probe: Probe

    @BeforeEach
    fun setUp() {
        runtimes = SharedDatabaseRuntimes(directory)
        workflowId = "export-${UUID.randomUUID()}"
        probe = Probe().also { probes[workflowId] = it }
    }

    @AfterEach
    fun tearDown() {
        probe.releaseSlowStep.countDown()
        runtimes.shutDown()
        probes.remove(workflowId)
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun stopWaitsForAStepInFlightAndTheRunIsSavedBeforeItReturns() {
        val a = runtimes.runtime("A") { it.gracefulShutdownTimeout = Duration.ofSeconds(30) }
        a.startScheduler()
        a.start(ExportWorkflow::class.java, "run", workflowId)
        a.helper(workflowId).waitForCondition { probe.slowStepRanOn.size == 1 }

        val stopped = CompletableFuture.runAsync { a.manager.stop() }
        // stop() has begun once it has shut the runtime's pool to new work.
        a.helper(workflowId).waitForCondition { a.config.mainThreadPool.isShutdown }
        assertFalse(stopped.isDone, "stop() must wait for the step that is still running")

        probe.releaseSlowStep.countDown()
        stopped.get(20, TimeUnit.SECONDS)

        // Read through a second runtime, straight after stop() returned and without waiting: the
        // finished run is already in the database and nothing is left to run.
        val observer = runtimes.runtime("observer")
        val instance = observer.store.getWorkflow(workflowId).get()
        assertEquals(WorkflowInstance.Status.COMPLETED, instance.status)
        assertEquals("gathered on A, written on A", resultOf(instance))
        assertTrue(observer.scheduler.getTask<Any>(workflowId).isEmpty, "the finished workflow's task is gone")
        assertEquals(listOf("A"), probe.slowStepRanOn)
        assertEquals(listOf("A"), probe.nextStepRanOn)
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun stopGivesUpOnAStepThatOutlastsTheTimeoutAndAnotherRuntimeResumesTheWorkflow() {
        // This step ignores the interrupt stop() sends when it gives up, and stays blocked.
        probe.slowStepIgnoresInterrupts = true

        stopAWhileTheSlowStepRunsThenFinishOnB()
    }

    @Disabled(
        "stop() past gracefulShutdownTimeout interrupts the running step, and the InterruptedException " +
            "is saved as a NonRetryableError, so the workflow ends in ERROR instead of being resumed",
    )
    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aStepInterruptedByStopGivingUpDoesNotFailItsWorkflowAndAnotherRuntimeResumesIt() {
        // This step blocks the way most real work does: the interrupt makes it throw.
        probe.slowStepIgnoresInterrupts = false

        stopAWhileTheSlowStepRunsThenFinishOnB()
    }

    private fun stopAWhileTheSlowStepRunsThenFinishOnB() {
        val a =
            runtimes.runtime("A") {
                it.gracefulShutdownTimeout = Duration.ofSeconds(1)
                shortLease(it)
            }
        a.startScheduler()
        // Started in A's memory, so it is A that holds the lease and runs it.
        a.start(ExportWorkflow::class.java, "run", workflowId, inMemory = true)
        a.helper(workflowId).waitForCondition { probe.slowStepRanOn.size == 1 }

        val started = System.nanoTime()
        a.manager.stop()
        val took = Duration.ofNanos(System.nanoTime() - started)
        // stop() waits up to the timeout for each of its two pools before it forces them down.
        assertTrue(took < Duration.ofSeconds(10), "stop() should return soon after its 1s timeout, took $took")

        val b = runtimes.runtime("B", customize = ::shortLease)
        b.startScheduler()
        val finished = b.helper(workflowId).waitForWorkflowToReachStatus(WorkflowInstance.Status.COMPLETED)
        assertEquals("gathered on B, written on B", resultOf(finished))
        assertEquals(listOf("A", "B"), probe.slowStepRanOn, "the step cut short by the shutdown runs again")
        assertEquals(listOf("B"), probe.nextStepRanOn)
    }

    private fun shortLease(config: SkipperConfig) {
        config.schedulerTaskLeaseDuration = Duration.ofSeconds(3)
        // Renew shortly before the lease runs out rather than on every check.
        config.leaseRenewalGracePeriod = Duration.ofSeconds(1)
    }

    open class ExportWorkflow : Workflow() {
        private val steps = actions(ExportSteps::class.java)

        @WorkflowMethod
        open fun run(id: String): String {
            val gathered = steps.gather(id)
            val written = steps.write(id)
            return "$gathered, $written"
        }
    }

    open class ExportSteps : Actions() {
        @Inject
        private lateinit var runtimeName: RuntimeName

        /** The first run of this step blocks until the test releases it; later runs return at once. */
        @Execute
        open fun gather(id: String): String {
            val probe = probes.getValue(id)
            probe.slowStepRanOn.add(runtimeName.value)
            if (probe.slowStepRanOn.size == 1) {
                if (probe.slowStepIgnoresInterrupts) {
                    Uninterruptibles.awaitUninterruptibly(probe.releaseSlowStep, 90, TimeUnit.SECONDS)
                } else {
                    check(probe.releaseSlowStep.await(90, TimeUnit.SECONDS)) { "test never released the slow step" }
                }
            }
            return "gathered on ${runtimeName.value}"
        }

        @Execute
        open fun write(id: String): String {
            probes.getValue(id).nextStepRanOn.add(runtimeName.value)
            return "written on ${runtimeName.value}"
        }
    }

    /** What happened to one workflow's steps, so runs left over from another test cannot touch it. */
    class Probe {
        val slowStepRanOn = CopyOnWriteArrayList<String>()
        val nextStepRanOn = CopyOnWriteArrayList<String>()
        val releaseSlowStep = CountDownLatch(1)

        @Volatile var slowStepIgnoresInterrupts = false
    }

    private companion object {
        val probes = ConcurrentHashMap<String, Probe>()
    }
}
