package com.airbnb.skipper.internal

import com.airbnb.skipper.ActionRateLimiter
import com.airbnb.skipper.Actions
import com.airbnb.skipper.CheckpointMode
import com.airbnb.skipper.ContextPropagator
import com.airbnb.skipper.EventPublisher
import com.airbnb.skipper.Execute
import com.airbnb.skipper.ExecutionMetricsCollector
import com.airbnb.skipper.FixedRetryStrategy
import com.airbnb.skipper.RateLimit
import com.airbnb.skipper.RateLimitDecision
import com.airbnb.skipper.RateLimitExceededError
import com.airbnb.skipper.TokenBucketActionRateLimiter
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
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class ActionRateLimitTest {
    open class MethodRateLimitedActions : Actions() {
        val invocations = AtomicInteger(0)

        init {
            retryStrategy = FixedRetryStrategy(Duration.ofSeconds(1), 1)
        }

        @Execute
        @RateLimit(key = "lms-service", permitsPerSecond = 1.0, jitterMillis = 0L)
        open fun callLms(): String {
            invocations.incrementAndGet()
            return "ok"
        }
    }

    @RateLimit(permitsPerSecond = 1.0, jitterMillis = 0L)
    open class ClassRateLimitedActions : Actions() {
        val invocations = AtomicInteger(0)

        init {
            retryStrategy = FixedRetryStrategy(Duration.ofSeconds(1), 1)
        }

        @Execute
        open fun ping(): String {
            invocations.incrementAndGet()
            return "pong"
        }
    }

    private val executorService = Executors.newSingleThreadExecutor()
    private lateinit var clock: Clock
    private lateinit var workflowStore: WorkflowStore
    private lateinit var eventPublisher: EventPublisher
    private lateinit var executionMetricsCollector: ExecutionMetricsCollector
    private lateinit var tracer: Tracer
    private lateinit var recordingMetrics: RecordingMetrics

    @BeforeEach
    fun setup() {
        clock = Clock.fixed(Instant.parse("2026-12-11T00:00:00Z"), ZoneId.of("UTC"))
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

    private fun newExecutor(rateLimiter: ActionRateLimiter): ActionExecutor =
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
            actionRateLimiter = rateLimiter,
        )

    private fun newExecContext(): ExecutionContext =
        ExecutionContext.builder()
            .workflow(TestUtils.getWorkflowInstance())
            .clock(clock)
            .executorService(executorService)
            .build()

    private fun newRequest(
        actions: Actions,
        method: Method,
        ctx: ExecutionContext,
    ): ActionExecutor.ExecuteActionRequest =
        ActionExecutor.ExecuteActionRequest.builder()
            .actionObject(actions)
            .proxyMethod(method)
            .originalMethod(method)
            .executionContext(ctx)
            .retryStrategy(actions.retryStrategy)
            .isCompensatingAction(false)
            .build()

    @Test
    fun throttledMethodThrowsRateLimitExceededWithoutInvokingOrExhaustingRetryBudget() {
        val actions = MethodRateLimitedActions()
        val executor = newExecutor(TokenBucketActionRateLimiter(clock))
        val method = MethodRateLimitedActions::class.java.getMethod("callLms")
        val ctx = newExecContext()

        // 1st call succeeds
        assertEquals("ok", executor.executeAction(newRequest(actions, method, ctx)))
        assertEquals(1, actions.invocations.get())

        // Subsequent calls beyond 1 TPS are throttled repeatedly without exhausting FixedRetryStrategy(1)
        val ctx2 = newExecContext()
        val retryReq = newRequest(actions, method, ctx2)

        repeat(5) {
            val err =
                assertThrows(RateLimitExceededError::class.java) {
                    executor.executeAction(retryReq)
                }
            assertEquals("lms-service", err.rateLimitKey)
            assertEquals(1000L, err.getNextRetryDelay().toMillis())
        }

        // Action was never invoked while throttled, no dirty checkpoints added, iteration still 0
        assertEquals(1, actions.invocations.get())
        assertTrue(ctx2.dirtyCheckpoints.isEmpty())
        assertEquals(0, ctx2.getActionIteration(MethodRateLimitedActions::class.java, "callLms"))
    }

    @Test
    fun classLevelRateLimitDefaultsKeyToActionClassAndMethod() {
        val actions = ClassRateLimitedActions()
        val rateLimiter =
            ActionRateLimiter { key, _ ->
                if (key == "ClassRateLimitedActions#ping") {
                    RateLimitDecision.Throttled(Duration.ofMillis(250))
                } else {
                    RateLimitDecision.Allowed
                }
            }
        val executor = newExecutor(rateLimiter)
        val method = ClassRateLimitedActions::class.java.getMethod("ping")
        val ctx = newExecContext()

        val err =
            assertThrows(RateLimitExceededError::class.java) {
                executor.executeAction(newRequest(actions, method, ctx))
            }
        assertEquals("ClassRateLimitedActions#ping", err.rateLimitKey)
        assertEquals(250L, err.getNextRetryDelay().toMillis())
        assertEquals(0, actions.invocations.get())
    }
}
