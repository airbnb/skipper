package com.airbnb.skipper.internal

import com.airbnb.skipper.Actions
import com.airbnb.skipper.CheckpointMode
import com.airbnb.skipper.CircuitBreaker
import com.airbnb.skipper.CircuitBreakerDecision
import com.airbnb.skipper.CircuitBreakerOpenError
import com.airbnb.skipper.ConsecutiveFailureActionCircuitBreaker
import com.airbnb.skipper.ContextPropagator
import com.airbnb.skipper.EventPublisher
import com.airbnb.skipper.Execute
import com.airbnb.skipper.ExecutionMetricsCollector
import com.airbnb.skipper.FixedRetryStrategy
import com.airbnb.skipper.RetryableError
import com.airbnb.skipper.internal.storage.WorkflowStore
import com.airbnb.skipper.internal.testutils.RecordingMetrics
import io.opentracing.Scope
import io.opentracing.Span
import io.opentracing.Tracer
import io.vavr.control.Option
import java.lang.reflect.Method
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class ActionCircuitBreakerTest {
    private class MutableClock(private var now: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneId.of("UTC")

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = now

        fun advance(duration: Duration) {
            now = now.plus(duration)
        }
    }

    open class ProtectedActions : Actions() {
        val invocations = AtomicInteger(0)
        val shouldFail = AtomicBoolean(false)

        init {
            retryStrategy = FixedRetryStrategy(Duration.ofSeconds(1), 1)
        }

        @Execute
        @CircuitBreaker(key = "downstream-lms", retryAfterMillis = 2000L, jitterMillis = 0L)
        open fun settle(): String {
            invocations.incrementAndGet()
            if (shouldFail.get()) {
                throw RetryableError("LMS 503")
            }
            return "settled"
        }
    }

    private val executorService = Executors.newSingleThreadExecutor()
    private lateinit var clock: MutableClock
    private lateinit var workflowStore: WorkflowStore
    private lateinit var eventPublisher: EventPublisher
    private lateinit var executionMetricsCollector: ExecutionMetricsCollector
    private lateinit var tracer: Tracer
    private lateinit var recordingMetrics: RecordingMetrics

    @BeforeEach
    fun setup() {
        clock = MutableClock(Instant.parse("2026-12-11T00:00:00Z"))
        workflowStore = mock()
        eventPublisher = mock()
        executionMetricsCollector = mock()
        tracer = mock()
        recordingMetrics = RecordingMetrics()

        val span = mock<Span>()
        val scope = mock<Scope>()
        whenever(executionMetricsCollector.createActionSpan(any())).thenReturn(span)
        whenever(tracer.activateSpan(span)).thenReturn(scope)
        whenever(workflowStore.getWorkflow(any())).thenReturn(Option.none())
    }

    private fun newExecutor(breaker: ConsecutiveFailureActionCircuitBreaker): ActionExecutor =
        ActionExecutor(
            workflowStore = workflowStore,
            defaultCheckpointMode = CheckpointMode.EVENTUAL_CHECKPOINT,
            metrics = recordingMetrics,
            errorMapper = ActionErrorMapper(DefaultExceptionClassifier()),
            eventPublisher = eventPublisher,
            executionMetricsCollector = executionMetricsCollector,
            tracer = tracer,
            contextPropagator = ContextPropagator.NOOP,
            featureGate = null,
            inFlightActions = InFlightActions(),
            actionCircuitBreaker = breaker,
        )

    private fun newRequest(
        actions: Actions,
        method: Method,
    ): ActionExecutor.ExecuteActionRequest =
        ActionExecutor.ExecuteActionRequest.builder()
            .actionObject(actions)
            .proxyMethod(method)
            .originalMethod(method)
            .executionContext(
                ExecutionContext.builder()
                    .workflow(TestUtils.getWorkflowInstance())
                    .clock(clock)
                    .executorService(executorService)
                    .build(),
            )
            .retryStrategy(actions.retryStrategy)
            .isCompensatingAction(false)
            .build()

    @Test
    fun opensAfterConsecutiveFailuresAndParksWithoutInvokingOrExhaustingRetryBudget() {
        val breaker =
            ConsecutiveFailureActionCircuitBreaker(
                failureThreshold = 2,
                openDuration = Duration.ofSeconds(10),
                clock = clock,
            )
        val executor = newExecutor(breaker)
        val actions = ProtectedActions()
        val method = ProtectedActions::class.java.getMethod("settle")

        actions.shouldFail.set(true)
        assertThrows(RetryableError::class.java) { executor.executeAction(newRequest(actions, method)) }
        assertThrows(RetryableError::class.java) { executor.executeAction(newRequest(actions, method)) }
        assertEquals(2, actions.invocations.get())

        // Circuit is now OPEN: calls reject immediately without invoking action
        repeat(4) {
            val openErr =
                assertThrows(CircuitBreakerOpenError::class.java) {
                    executor.executeAction(newRequest(actions, method))
                }
            assertEquals("downstream-lms", openErr.circuitKey)
            assertEquals(10_000L, openErr.getNextRetryDelay().toMillis())
        }
        assertEquals(2, actions.invocations.get())

        // Advance past openDuration -> single half-open probe allowed; success closes circuit
        clock.advance(Duration.ofSeconds(10))
        actions.shouldFail.set(false)
        assertEquals("settled", executor.executeAction(newRequest(actions, method)))
        assertEquals(3, actions.invocations.get())
        assertTrue(breaker.beforeExecute("downstream-lms") is CircuitBreakerDecision.Allow)
    }
}
