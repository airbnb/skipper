package com.airbnb.skipper.integtest

import com.airbnb.skipper.Actions
import com.airbnb.skipper.Execute
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.WorkflowMethod
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

/**
 * Fair share between workflow classes, on the default feature gates and a small concurrency
 * limit: one class floods the scheduler, and a few workflows of another class that arrive behind
 * the flood are still run long before the flood has drained.
 */
@Execution(ExecutionMode.SAME_THREAD)
class FairShareEndToEndTest {
    private lateinit var runtime: EndToEndRuntime

    @BeforeEach
    fun setUp() {
        Work.reset()
        runtime = EndToEndRuntime { it.config.schedulerMaxConcurrentTasks = LIMIT }
    }

    @AfterEach
    fun tearDown() {
        Work.floodGate.countDown()
        runtime.close()
    }

    @Test
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    fun aFewWorkflowsOfOneClassAreNotStuckBehindAFloodOfAnother() {
        // The flood fills every slot and then stalls there, with the rest of it queued up behind.
        val flood = (1..FLOOD).map { runtime.startAsync(FloodWorkflow::class.java) }
        runtime.awaitCondition { Work.floodInFlight.get() == LIMIT }
        assertEquals(LIMIT, Work.floodStarted.get())

        // The other class arrives last, behind the whole flood.
        val few = (1..FEW).map { runtime.startAsync(UrgentWorkflow::class.java) }

        Work.floodGate.countDown()
        few.forEach { runtime.await(it, WorkflowInstance.Status.COMPLETED) }

        // What is promised: while both classes have work ready, a fetch with room for both takes at
        // least one task of each, and a fetch with room for one picks either class with an even
        // chance. So the few need only a handful of fetches, in which the flood advances by about
        // as many tasks, not by its whole backlog. Without fair share a fetch is a random sample of
        // everything ready, and the last of the few would on average start after three quarters
        // of the flood. Half the flood is a bound the first cannot miss and the second rarely meets.
        val floodStartedBeforeTheLastOfTheFew = Work.floodStartedWhenUrgentRan.maxOrNull()!!
        assertEquals(FEW, Work.floodStartedWhenUrgentRan.size)
        assertTrue(
            floodStartedBeforeTheLastOfTheFew <= FLOOD / 2,
            "the last of the few started only after $floodStartedBeforeTheLastOfTheFew of $FLOOD flood workflows",
        )

        // The flood still drains completely, every workflow run once.
        flood.forEach { runtime.await(it, WorkflowInstance.Status.COMPLETED) }
        assertEquals(FLOOD, Work.floodStarted.get())
        assertTrue(Work.maxInFlight.get() <= LIMIT, "ran ${Work.maxInFlight.get()} at once, over the limit of $LIMIT")
    }

    open class FloodWorkflow : Workflow() {
        private val work = actions(Work::class.java)

        @WorkflowMethod
        open fun run(): CompletableFuture<String> = CompletableFuture.completedFuture(work.floodStep())
    }

    open class UrgentWorkflow : Workflow() {
        private val work = actions(Work::class.java)

        @WorkflowMethod
        open fun run(): CompletableFuture<String> = CompletableFuture.completedFuture(work.urgentStep())
    }

    open class Work : Actions() {
        @Execute
        open fun floodStep(): String {
            floodStarted.incrementAndGet()
            floodInFlight.incrementAndGet()
            track {
                check(floodGate.await(120, TimeUnit.SECONDS)) { "test never opened the flood gate" }
            }
            floodInFlight.decrementAndGet()
            return "done"
        }

        @Execute
        open fun urgentStep(): String {
            track { floodStartedWhenUrgentRan.add(floodStarted.get()) }
            return "done"
        }

        private fun track(step: () -> Unit) {
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
            try {
                step()
            } finally {
                inFlight.decrementAndGet()
            }
        }

        companion object {
            val floodStarted = AtomicInteger()
            val floodInFlight = AtomicInteger()
            val inFlight = AtomicInteger()
            val maxInFlight = AtomicInteger()
            val floodStartedWhenUrgentRan = ConcurrentLinkedQueue<Int>()

            @Volatile var floodGate = CountDownLatch(1)

            fun reset() {
                floodStarted.set(0)
                floodInFlight.set(0)
                inFlight.set(0)
                maxInFlight.set(0)
                floodStartedWhenUrgentRan.clear()
                floodGate = CountDownLatch(1)
            }
        }
    }

    private companion object {
        const val LIMIT = 2
        const val FLOOD = 60
        const val FEW = 3
    }
}
