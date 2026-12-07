package com.airbnb.skipper.integtest

import com.airbnb.skipper.OptimisticLockingError
import com.airbnb.skipper.SignalMethod
import com.airbnb.skipper.StateField
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.WorkflowMethod
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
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
 * Several senders signal one waiting workflow at the same moment. Each signal reads the stored
 * state, changes it and writes it back, so two that overlap must not both win: every signal the
 * sender was told succeeded has to be in the state exactly once.
 */
@Execution(ExecutionMode.SAME_THREAD)
class ConcurrentSignalsTest {
    private lateinit var runtime: EndToEndRuntime
    private val senders = Executors.newFixedThreadPool(SENDERS)

    @BeforeEach
    fun setUp() {
        runtime = EndToEndRuntime()
    }

    @AfterEach
    fun tearDown() {
        senders.shutdownNow()
        runtime.close()
    }

    @Test
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    fun everySignalThatWasAcceptedIsAppliedExactlyOnce() {
        val id = runtime.startAsync(CounterWorkflow::class.java)
        runtime.await(id, WorkflowInstance.Status.WAITING)

        val accepted = AtomicInteger()
        val rejected = ConcurrentLinkedQueue<Throwable>()
        val allReady = CountDownLatch(SENDERS)
        val go = CountDownLatch(1)
        val finished = CountDownLatch(SENDERS)
        repeat(SENDERS) {
            senders.execute {
                // One proxy per sender, as separate callers would have.
                val workflow = runtime.factory(CounterWorkflow::class.java, id)
                allReady.countDown()
                go.await()
                repeat(SIGNALS_PER_SENDER) {
                    try {
                        workflow.increment()
                        accepted.incrementAndGet()
                    } catch (
                        @Suppress("TooGenericExceptionCaught") e: Throwable
                    ) {
                        rejected.add(e)
                    }
                }
                finished.countDown()
            }
        }
        assertTrue(allReady.await(30, TimeUnit.SECONDS))
        go.countDown()
        assertTrue(finished.await(3, TimeUnit.MINUTES), "the senders never finished")

        // A sender may give up after its retries when it keeps losing the race to write. That is
        // the only reason a signal may be turned away here, and such a signal must not be counted.
        rejected.forEach { assertTrue(it is OptimisticLockingError, "a signal failed for another reason: $it") }
        assertEquals(SENDERS * SIGNALS_PER_SENDER, accepted.get() + rejected.size)
        assertTrue(accepted.get() > 0, "no signal got through at all")

        val settled = runtime.await(id, WorkflowInstance.Status.WAITING)
        assertEquals(accepted.get(), settled.state.get("count").get(), "accepted signals and the stored count differ")

        runtime.factory(CounterWorkflow::class.java, id).finish()
        runtime.await(id, WorkflowInstance.Status.COMPLETED)
        assertEquals("counted ${accepted.get()}", runtime.storedResult(id))
    }

    /** Counts signals until it is told to finish. */
    open class CounterWorkflow : Workflow() {
        @StateField var count = 0

        @StateField var finished = false

        @WorkflowMethod
        open fun run(): CompletableFuture<String> {
            waitUntil { finished }
            return CompletableFuture.completedFuture("counted $count")
        }

        @SignalMethod
        open fun increment() {
            count++
        }

        @SignalMethod
        open fun finish() {
            finished = true
        }
    }

    private companion object {
        const val SENDERS = 8
        const val SIGNALS_PER_SENDER = 5
    }
}
