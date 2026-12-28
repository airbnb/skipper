package com.airbnb.skipper.integtest

import com.airbnb.skipper.ComponentFactory
import com.airbnb.skipper.FeatureGate
import com.airbnb.skipper.IWorkflowFactory
import com.airbnb.skipper.InMemoryFeatureGate
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowCallbackHandler
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.internal.SkipperEngine
import com.airbnb.skipper.internal.SkipperSchedulerManager
import com.airbnb.skipper.internal.api.RunRequest
import com.airbnb.skipper.internal.scheduler.Scheduler
import com.airbnb.skipper.internal.storage.WorkflowStore
import com.airbnb.skipper.testutils.TestHelper
import com.airbnb.skipper.testutils.TestRequestContext
import com.airbnb.skipper.testutils.TestRuntime
import com.airbnb.skipper.util.ExtraRequestData
import java.util.UUID
import java.util.concurrent.CompletableFuture

/**
 * A whole Skipper runtime for one end-to-end test: real store, real scheduler, real scheduler
 * manager.
 *
 * It runs on the feature gates a host gets when it configures nothing ([InMemoryFeatureGate] with
 * each key's declared default), not on the all-off mock that [TestRuntime] installs. A test that
 * needs a gate in another position passes it in [gateOverrides].
 *
 * @param customize changes to the configuration, applied before the runtime is built.
 */
internal class EndToEndRuntime(
    gateOverrides: Map<FeatureGate.Keys, Boolean> = emptyMap(),
    customize: (TestRuntime) -> Unit = {},
) : AutoCloseable {
    private val deps = TestRuntime()

    val engine: SkipperEngine
    val store: WorkflowStore
    val scheduler: Scheduler
    val factory: IWorkflowFactory
    private val manager: SkipperSchedulerManager

    init {
        deps.config.featureGate = ComponentFactory { InMemoryFeatureGate(gateOverrides) }
        customize(deps)
        val runtime = deps.runtime
        engine = runtime.skipperEngine.get()
        store = runtime.workflowStore.get()
        scheduler = runtime.scheduler.get()
        factory = runtime.workflowFactory.get()
        manager = runtime.skipperSchedulerManager.get()
        manager.start()
    }

    fun helper(workflowId: String): TestHelper = TestHelper(engine, scheduler, workflowId)

    /**
     * Starts a workflow and hands it to the scheduler, so a task handler thread runs it and the
     * calling test thread is free to drive it. Returns the new workflow id.
     */
    fun startAsync(
        workflowClass: Class<out Workflow>,
        method: String = "run",
        input: Any? = null,
        requestContext: Any? = TestRequestContext.builder().build(),
        callbackHandler: Class<out WorkflowCallbackHandler>? = null,
    ): String {
        val id = "${workflowClass.simpleName}-${UUID.randomUUID()}"
        engine.startWorkflow(
            RunRequest.builder()
                .workflowId(id)
                .workflowClass(workflowClass)
                .workflowMethod(method)
                .input(input)
                .requestContext(requestContext)
                .callbackHandler(callbackHandler)
                .extraRequestData(ExtraRequestData())
                .runAsync(true)
                .build(),
        )
        return id
    }

    /** The instance as it is stored right now. */
    fun stored(workflowId: String): WorkflowInstance = store.getWorkflow(workflowId).get()

    /** Waits until the workflow is in [status] and its task has left the scheduler. */
    fun await(
        workflowId: String,
        status: WorkflowInstance.Status,
    ): WorkflowInstance = helper(workflowId).waitForWorkflowToReachStatus(setOf(status), maxAttempts = 300, sleepTimeMs = 50)

    /** Polls until [condition] holds, failing the test if it never does. */
    fun awaitCondition(condition: () -> Boolean) = helper("unused").waitForCondition(condition, maxAttempts = 400, sleepTimeMs = 50)

    /** The value a COMPLETED workflow returned, whether or not its method returns a future. */
    fun storedResult(workflowId: String): Any? {
        val result = stored(workflowId).result.get()
        return if (result is CompletableFuture<*>) result.get() else result
    }

    override fun close() {
        manager.forceStop()
    }
}
