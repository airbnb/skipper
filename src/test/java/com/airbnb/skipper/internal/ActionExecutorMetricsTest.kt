package com.airbnb.skipper.internal

import com.airbnb.skipper.Actions
import com.airbnb.skipper.CheckpointMode
import com.airbnb.skipper.ContextPropagator
import com.airbnb.skipper.EventPublisher
import com.airbnb.skipper.Execute
import com.airbnb.skipper.ExecutionMetricsCollector
import com.airbnb.skipper.FeatureGate
import com.airbnb.skipper.FixedRetryStrategy
import com.airbnb.skipper.InMemoryFeatureGate
import com.airbnb.skipper.NoOpMetrics
import com.airbnb.skipper.NonRetryableError
import com.airbnb.skipper.WorkflowCancelledException
import com.airbnb.skipper.internal.storage.WorkflowStore
import com.airbnb.skipper.metrics.SkipperCounter
import com.airbnb.skipper.metrics.SkipperTimer
import io.opentracing.Scope
import io.opentracing.Span
import io.opentracing.Tracer
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/**
 * [ActionExecutor] reports the same two metrics for every action, whichever way it returns: one
 * `actionExecutionResult` count and one `actionExecutionTime` observation per execution. For an action
 * that returns a future, which includes every Kotlin suspend action, both are reported when the future
 * completes, not when the method returns.
 */
class ActionExecutorMetricsTest {
    private val metrics = TaggedMetrics()
    private val inFlightActions = InFlightActions()
    private lateinit var mockClock: Clock
    private lateinit var actionExecutor: ActionExecutor
    private lateinit var cancellingExecutor: ActionExecutor
    private lateinit var executionContext: ExecutionContext

    @BeforeEach
    fun setup() {
        mockClock = mock(Clock::class.java)
        `when`(mockClock.instant()).thenReturn(Instant.EPOCH)
        val collector = mock(ExecutionMetricsCollector::class.java)
        val tracer = mock(Tracer::class.java)
        `when`(collector.createActionSpan(org.mockito.ArgumentMatchers.any())).thenReturn(mock(Span::class.java))
        `when`(tracer.activateSpan(org.mockito.ArgumentMatchers.any())).thenReturn(mock(Scope::class.java))

        fun executor(featureGate: FeatureGate?) =
            ActionExecutor(
                mock(WorkflowStore::class.java),
                CheckpointMode.EVENTUAL_CHECKPOINT,
                metrics,
                ActionErrorMapper(DefaultExceptionClassifier()),
                mock(EventPublisher::class.java),
                collector,
                tracer,
                ContextPropagator.NOOP,
                featureGate,
                inFlightActions,
            )
        actionExecutor = executor(null)
        cancellingExecutor =
            executor(InMemoryFeatureGate(mapOf(FeatureGate.Keys.INFLIGHT_CANCELLATION_INTERRUPT to true)))
    }

    open class DemoActions : Actions() {
        val pending = CompletableFuture<String>()

        @Execute
        fun greet(name: String): String = "Hello $name"

        @Execute
        fun refuse(name: String): String = throw IllegalStateException("no $name")

        @Execute
        suspend fun greetSuspending(name: String): String = "Hello $name"

        @Execute
        suspend fun refuseSuspending(name: String): String = throw NonRetryableError("no $name")

        @Execute
        fun greetLater(name: String): CompletableFuture<String> = pending
    }

    @Test
    fun `a synchronous action is counted and timed once when it returns`() {
        execute("greet")

        assertThat(metrics.results())
            .containsExactly(mapOf("actionClass" to "DemoActions", "actionMethod" to "greet", "result" to "success"))
        assertThat(metrics.timerStops()).isEqualTo(1)
    }

    @Test
    fun `a synchronous action that throws is counted as an error with what it threw`() {
        assertThatThrownBy { execute("refuse") }.isInstanceOf(Exception::class.java)

        val tags = metrics.results().single()
        assertThat(tags).containsEntry("result", "error").containsEntry("cause", "IllegalStateException")
        assertThat(tags).containsKeys("actionClass", "actionMethod", "error")
        assertThat(metrics.timerStops()).isEqualTo(1)
    }

    @Test
    fun `a suspend action is counted and timed once`() {
        (execute("greetSuspending") as CompletableFuture<*>).get(5, TimeUnit.SECONDS)

        assertThat(metrics.results())
            .containsExactly(
                mapOf("actionClass" to "DemoActions", "actionMethod" to "greetSuspending", "result" to "success")
            )
        assertThat(metrics.timerStops()).isEqualTo(1)
    }

    @Test
    fun `a suspend action that throws is counted as an error with what it threw`() {
        val future = execute("refuseSuspending") as CompletableFuture<*>
        assertThatThrownBy { future.get(5, TimeUnit.SECONDS) }.hasCauseInstanceOf(NonRetryableError::class.java)

        assertThat(metrics.results())
            .containsExactly(
                mapOf(
                    "actionClass" to "DemoActions",
                    "actionMethod" to "refuseSuspending",
                    "result" to "error",
                    "error" to "NonRetryableError",
                    "cause" to "NonRetryableError",
                )
            )
        assertThat(metrics.timerStops()).isEqualTo(1)
    }

    @Test
    fun `an action returning a future is counted and timed when the future completes`() {
        val actions = DemoActions()
        val future = execute("greetLater", actions) as CompletableFuture<*>

        // The method has returned but the work behind the future has not finished.
        assertThat(metrics.results()).isEmpty()
        assertThat(metrics.timerStops()).isEqualTo(0)

        actions.pending.complete("Hello World")
        assertThat(future.get(5, TimeUnit.SECONDS)).isEqualTo("Hello World")

        assertThat(metrics.results().single()).containsEntry("result", "success")
        assertThat(metrics.timerStops()).isEqualTo(1)
    }

    @Test
    fun `an action whose future fails is counted as an error with what the future failed with`() {
        val actions = DemoActions()
        val future = execute("greetLater", actions) as CompletableFuture<*>

        actions.pending.completeExceptionally(IllegalStateException("backend down"))
        assertThatThrownBy { future.get(5, TimeUnit.SECONDS) }.isInstanceOf(Exception::class.java)

        val tags = metrics.results().single()
        assertThat(tags).containsEntry("result", "error").containsEntry("cause", "IllegalStateException")
        assertThat(tags).containsKey("error")
        assertThat(metrics.timerStops()).isEqualTo(1)
    }

    @Test
    fun `a cancel that ends the wait on a future is timed once and not counted as a result`() {
        // Like an interrupted synchronous action, the run ends as cancelled, so it counts as neither a success nor an error.
        val actions = DemoActions()
        val future = execute("greetLater", actions, cancellingExecutor) as CompletableFuture<*>

        assertThat(inFlightActions.interrupt(executionContext.workflow.workflowId)).isTrue()

        assertThatThrownBy { future.get(5, TimeUnit.SECONDS) }.hasCauseInstanceOf(WorkflowCancelledException::class.java)
        assertThat(metrics.results()).isEmpty()
        assertThat(metrics.timerStops()).isEqualTo(1)
    }

    @Test
    fun `a metrics failure does not lose the checkpoint or the result of a successful async action`() {
        metrics.failing = true
        val actions = DemoActions()
        val future = execute("greetLater", actions) as CompletableFuture<*>

        actions.pending.complete("Hello World")

        assertThat(future.get(5, TimeUnit.SECONDS)).isEqualTo("Hello World")
        val checkpoint = executionContext.dirtyCheckpoints.single()
        assertThat(checkpoint.isResultIsAsync).isTrue()
        assertThat(checkpoint.isTransient).isFalse()
    }

    @Test
    fun `a metrics failure does not lose the checkpoint or the error of a failed async action`() {
        metrics.failing = true
        val actions = DemoActions()
        val future = execute("greetLater", actions) as CompletableFuture<*>

        actions.pending.completeExceptionally(IllegalStateException("backend down"))

        assertThatThrownBy { future.get(5, TimeUnit.SECONDS) }
            .hasCauseInstanceOf(NonRetryableError::class.java)
            .hasMessageContaining("backend down")
        assertThat(executionContext.dirtyCheckpoints.single().isResultIsAsync).isTrue()
    }

    @Test
    fun `a timer failure does not lose the checkpoint or the result of a successful synchronous action`() {
        metrics.failingTimer = true

        assertThat(execute("greet")).isEqualTo("Hello World")

        val checkpoint = executionContext.dirtyCheckpoints.single()
        assertThat(checkpoint.isResultIsAsync).isFalse()
        assertThat(checkpoint.isTransient).isFalse()
    }

    @Test
    fun `a timer failure does not lose the checkpoint or the error of a failed synchronous action`() {
        metrics.failingTimer = true

        assertThatThrownBy { execute("refuse") }
            .isInstanceOf(NonRetryableError::class.java)
            .hasMessageContaining("no World")
        assertThat(executionContext.dirtyCheckpoints.single().isResultIsAsync).isFalse()
    }

    @Test
    fun `a metrics failure does not turn a successful synchronous action into a retried failure`() {
        metrics.failing = true

        assertThat(execute("greet")).isEqualTo("Hello World")

        val checkpoint = executionContext.dirtyCheckpoints.single()
        assertThat(checkpoint.isResultIsAsync).isFalse()
        assertThat(checkpoint.isTransient).isFalse()
        assertThat(checkpoint.result.isRight).isTrue()
    }

    @Test
    fun `a metrics failure does not replace the error of a failed synchronous action`() {
        metrics.failing = true

        assertThatThrownBy { execute("refuse") }
            .isInstanceOf(NonRetryableError::class.java)
            .hasMessageContaining("no World")
        assertThat(executionContext.dirtyCheckpoints.single().isResultIsAsync).isFalse()
    }

    private fun execute(
        methodName: String,
        actions: DemoActions = DemoActions(),
        executor: ActionExecutor = actionExecutor,
    ): Any? {
        val method = DemoActions::class.java.declaredMethods.first { it.name == methodName }
        executionContext =
            ExecutionContext
                .builder()
                .workflow(TestUtils.getWorkflowInstance())
                .clock(mockClock)
                .executorService(Executors.newSingleThreadExecutor())
                .build()
        return executor.executeAction(
            ActionExecutor.ExecuteActionRequest
                .builder()
                .actionObject(actions)
                .proxyMethod(method)
                .originalMethod(method)
                .arg(arrayOf<Any>("World"))
                .executionContext(executionContext)
                .retryStrategy(FixedRetryStrategy(Duration.ofSeconds(1), 1))
                .build()
        )
    }

    /** Records the tags of every `actionExecutionResult` increment and every stop of an `actionExecutionTime` timer. */
    private class TaggedMetrics : NoOpMetrics() {
        private val resultTags = CopyOnWriteArrayList<Map<String, String>>()
        private val stops = CopyOnWriteArrayList<String>()

        @Volatile var failing = false

        /** Only the timer throws; the result counter keeps working. */
        @Volatile var failingTimer = false

        fun results(): List<Map<String, String>> = resultTags.toList()

        fun timerStops(): Int = stops.size

        override fun counter(
            tags: Map<String, String>,
            vararg names: String
        ): SkipperCounter {
            if (names.last() != "actionExecutionResult") return super.counter(tags, *names)
            return object : SkipperCounter {
                override fun inc() {
                    if (failing) throw IllegalArgumentException("label names do not match")
                    resultTags.add(tags.toMap())
                }

                override fun inc(n: Long) = inc()
            }
        }

        override fun timer(
            tags: Map<String, String>,
            vararg names: String
        ): SkipperTimer {
            if (names.last() != "actionExecutionTime") return super.timer(tags, *names)
            return object : SkipperTimer {
                override fun update(duration: Duration) = Unit

                override fun update(
                    duration: Long,
                    unit: TimeUnit
                ) = Unit

                override fun <T> time(event: Callable<T>): T = event.call()

                override fun time(): SkipperTimer.Context =
                    object : SkipperTimer.Context {
                        override fun stop(): Long {
                            if (failing || failingTimer) throw IllegalStateException("timer backend rejected the sample")
                            stops.add(names.last())
                            return 0
                        }

                        override fun close() {
                            stop()
                        }
                    }
            }
        }
    }
}
