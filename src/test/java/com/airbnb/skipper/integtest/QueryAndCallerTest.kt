package com.airbnb.skipper.integtest

import com.airbnb.skipper.Actions
import com.airbnb.skipper.Execute
import com.airbnb.skipper.FeatureGate
import com.airbnb.skipper.QueryMethod
import com.airbnb.skipper.SignalMethod
import com.airbnb.skipper.StateField
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.WorkflowMethod
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

/**
 * The read side and the caller side of a workflow: a query that takes an argument, asked at every
 * stage of the workflow's life; picking up the workflow's result after a signal resumed it; and
 * how long a caller keeps waiting for a workflow that runs elsewhere.
 */
@Execution(ExecutionMode.SAME_THREAD)
class QueryAndCallerTest {
    private lateinit var runtime: EndToEndRuntime
    private val callers = Executors.newCachedThreadPool()

    @BeforeEach
    fun setUp() {
        Packing.reset()
        runtime =
            EndToEndRuntime {
                it.config.resultPollingTimeLimit = POLLING_LIMIT
            }
    }

    @AfterEach
    fun tearDown() {
        Packing.finish.countDown()
        callers.shutdownNow()
        runtime.close()
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aQueryWithAnArgumentAnswersFromTheStoredStateWhileWaitingRunningAndCompleted() {
        val id = runtime.startAsync(OrderWorkflow::class.java)
        runtime.await(id, WorkflowInstance.Status.WAITING)
        val workflow = runtime.factory(OrderWorkflow::class.java, id)
        assertEquals(0, workflow.itemsCosting(5), "waiting, nothing ordered yet")

        // The first item wakes the workflow into a packing step that the test holds open.
        workflow.addItem(5)
        assertTrue(Packing.started.await(60, TimeUnit.SECONDS), "the packing step never started")
        assertEquals(WorkflowInstance.Status.RUNNING, runtime.stored(id).status)
        assertEquals(1, workflow.itemsCosting(5), "running")
        assertEquals(0, workflow.itemsCosting(7), "running, another argument")

        Packing.finish.countDown()
        runtime.await(id, WorkflowInstance.Status.WAITING)
        workflow.addItem(7)
        runtime.await(id, WorkflowInstance.Status.WAITING)
        workflow.addItem(5)
        runtime.await(id, WorkflowInstance.Status.WAITING)
        assertEquals(2, workflow.itemsCosting(5), "waiting again")
        assertEquals(1, workflow.itemsCosting(7), "waiting again, another argument")

        workflow.checkOut()
        runtime.await(id, WorkflowInstance.Status.COMPLETED)
        assertEquals("3 items", runtime.storedResult(id))
        assertEquals(2, workflow.itemsCosting(5), "completed")
        assertEquals(1, workflow.itemsCosting(7), "completed, another argument")
        assertEquals(0, workflow.itemsCosting(9), "completed, an argument that matches nothing")
        assertEquals(1, Packing.runs.get(), "queries never ran the workflow")
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aQueryOnAWorkflowThatWasNeverStartedThrows() {
        val workflow = runtime.factory(OrderWorkflow::class.java, "never-started-${UUID.randomUUID()}")

        assertThrows(IllegalStateException::class.java) { workflow.itemsCosting(5) }
    }

    /**
     * `getResultFor` hands out the result future of the run a signal woke up. That future lives in
     * the process that sent the signal, so this test turns off the default that sends the woken run
     * through the scheduler, and lets it run in the sender's process.
     */
    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun whenTheSignalResumesTheWorkflowInProcessGetResultForReturnsTheWorkflowResult() {
        restartResumingSignalsInProcess()

        assertEquals("hello Ada", resultAfterTheResumingSignal("greetLater") { it.getResultFor(it::greetLater) })
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    @Disabled(
        "suspected bug: on default feature gates a signal resumes the workflow through the scheduler, " +
            "and the future getResultFor returns is then never completed",
    )
    fun onDefaultGatesGetResultForReturnsTheWorkflowResultAfterTheResumingSignal() {
        assertEquals("hello Ada", resultAfterTheResumingSignal("greetLater") { it.getResultFor(it::greetLater) })
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    @Disabled(
        "suspected bug: getResultFor throws ClassCastException for a workflow method that returns a plain " +
            "value instead of a CompletableFuture, which is the shape its own example uses",
    )
    fun getResultForReturnsTheResultOfAWorkflowMethodThatReturnsAPlainValue() {
        restartResumingSignalsInProcess()

        assertEquals("hello Ada", resultAfterTheResumingSignal("greet") { it.getResultFor(it::greet) })
    }

    private fun restartResumingSignalsInProcess() {
        runtime.close()
        runtime = EndToEndRuntime(mapOf(FeatureGate.Keys.FORCE_SIGNAL_WORKFLOW_EXEC_IN_SCHEDULER to false))
    }

    /**
     * Parks a [GreetingWorkflow] in [method], resumes it with a signal, and returns what the result
     * handle taken with [handle] completes with. The handle is taken and read on another thread
     * with a time limit, because a handle that never completes would otherwise hang the test.
     */
    private fun resultAfterTheResumingSignal(
        method: String,
        handle: (GreetingWorkflow) -> CompletableFuture<*>,
    ): Any? {
        val id = runtime.startAsync(GreetingWorkflow::class.java, method = method, input = "Ada")
        runtime.await(id, WorkflowInstance.Status.WAITING)
        val workflow = runtime.factory(GreetingWorkflow::class.java, id)

        workflow.proceed()
        val result = callers.submit<Any?> { handle(workflow).get(RESULT_HANDLE_LIMIT.seconds, TimeUnit.SECONDS) }
        val value =
            try {
                result.get(RESULT_HANDLE_LIMIT.seconds + 5, TimeUnit.SECONDS)
            } catch (e: TimeoutException) {
                throw AssertionError("the result handle did not complete within $RESULT_HANDLE_LIMIT of the signal", e)
            } catch (e: ExecutionException) {
                if (e.cause is TimeoutException) {
                    throw AssertionError("the result handle did not complete within $RESULT_HANDLE_LIMIT of the signal", e)
                }
                throw AssertionError("the result handle failed: ${e.cause}", e)
            }
        assertEquals(WorkflowInstance.Status.COMPLETED, runtime.stored(id).status)
        return value
    }

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    fun aCallerOfAWorkflowRunningElsewhereGivesUpAfterThePollingLimitWhileTheWorkflowCarriesOn() {
        val id = "order-${UUID.randomUUID()}"
        // runAsync hands the workflow to the scheduler; the future the caller gets back polls for
        // the workflow's result.
        val workflow = runtime.factory(PackOnlyWorkflow::class.java, id, null, null, null, true)
        val started = System.nanoTime()
        val result = workflow.run()

        val failure = runCatching { result.get(60, TimeUnit.SECONDS) }.exceptionOrNull()
        val waited = Duration.ofNanos(System.nanoTime() - started)
        val timeout = generateSequence(failure) { it.cause }.firstOrNull { it is TimeoutException }
        assertEquals(
            "unable to get workflow result within the time limit",
            timeout?.message,
            "the caller should be told the polling limit ran out, but got $failure",
        )
        assertTrue(waited >= POLLING_LIMIT, "the caller gave up after $waited, before the limit of $POLLING_LIMIT")

        // The caller gave up; the workflow did not.
        assertTrue(Packing.started.await(60, TimeUnit.SECONDS))
        assertEquals(WorkflowInstance.Status.RUNNING, runtime.stored(id).status)
        Packing.finish.countDown()
        runtime.await(id, WorkflowInstance.Status.COMPLETED)
        assertEquals("packed", runtime.storedResult(id))
        assertEquals(1, Packing.runs.get())
    }

    /** Collects item prices until checkout, packing once after the first item arrives. */
    open class OrderWorkflow : Workflow() {
        private val packing = actions(Packing::class.java)

        // Kept as text, one price per line: state fields have to be simple serializable values.
        @StateField var prices = ""

        @StateField var checkedOut = false

        @WorkflowMethod
        open fun run(): CompletableFuture<String> {
            waitUntil { prices.isNotEmpty() }
            packing.pack()
            waitUntil { checkedOut }
            return CompletableFuture.completedFuture("${prices.lines().size} items")
        }

        @SignalMethod
        open fun addItem(price: Int) {
            prices = if (prices.isEmpty()) "$price" else "$prices\n$price"
        }

        @SignalMethod
        open fun checkOut() {
            checkedOut = true
        }

        @QueryMethod
        open fun itemsCosting(price: Int): Int = prices.lines().count { it == price.toString() }
    }

    /** Greets once it is told to proceed, from a plain method and from one that returns a future. */
    open class GreetingWorkflow : Workflow() {
        @StateField var mayProceed = false

        @WorkflowMethod
        open fun greet(name: String): String {
            waitUntil { mayProceed }
            return "hello $name"
        }

        @WorkflowMethod
        open fun greetLater(name: String): CompletableFuture<String> {
            waitUntil { mayProceed }
            return CompletableFuture.completedFuture("hello $name")
        }

        @SignalMethod
        open fun proceed() {
            mayProceed = true
        }
    }

    open class PackOnlyWorkflow : Workflow() {
        private val packing = actions(Packing::class.java)

        @WorkflowMethod(returnType = String::class)
        open fun run(): CompletableFuture<String> = CompletableFuture.completedFuture(packing.pack())
    }

    open class Packing : Actions() {
        @Execute
        open fun pack(): String {
            runs.incrementAndGet()
            started.countDown()
            check(finish.await(90, TimeUnit.SECONDS)) { "test never let the packing finish" }
            return "packed"
        }

        companion object {
            val runs = AtomicInteger()

            @Volatile var started = CountDownLatch(1)

            @Volatile var finish = CountDownLatch(1)

            fun reset() {
                runs.set(0)
                started = CountDownLatch(1)
                finish = CountDownLatch(1)
            }
        }
    }

    private companion object {
        val POLLING_LIMIT: Duration = Duration.ofSeconds(3)
        val RESULT_HANDLE_LIMIT: Duration = Duration.ofSeconds(20)
    }
}
