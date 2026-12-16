package com.airbnb.skipper.integtest

import com.airbnb.skipper.ComponentFactory
import com.airbnb.skipper.IWorkflowFactory
import com.airbnb.skipper.InMemoryFeatureGate
import com.airbnb.skipper.InMemoryKnobs
import com.airbnb.skipper.SkipperConfig
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.internal.SkipperEngine
import com.airbnb.skipper.internal.SkipperSchedulerManager
import com.airbnb.skipper.internal.api.RunRequest
import com.airbnb.skipper.internal.scheduler.Scheduler
import com.airbnb.skipper.internal.scheduler.sqlite.SqliteScheduler
import com.airbnb.skipper.internal.storage.WorkflowStore
import com.airbnb.skipper.internal.storage.sqlite.SqliteWorkflowStore
import com.airbnb.skipper.testutils.TestHelper
import com.airbnb.skipper.testutils.TestRequestContext
import com.airbnb.skipper.testutils.TestRuntime
import com.airbnb.skipper.util.ExtraRequestData
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Which runtime an action ran on. Each runtime binds its own, and actions get it injected. */
class RuntimeName(val value: String)

/**
 * Builds several Skipper runtimes over one SQLite database file, the way several processes of one
 * service share a database. Each runtime has its own configuration, thread pools, store and
 * scheduler connections, so the database is all they have in common.
 *
 * `TestRuntime` on its own gives every runtime a private in-memory database, a random tenant and a
 * feature gate that answers false for everything. Here the runtimes get the same file, the tenant
 * the test names, and the default feature gate and knobs, so they run the configuration a service
 * gets out of the box.
 */
class SharedDatabaseRuntimes(
    directory: Path,
) {
    private val databasePath = directory.resolve("skipper.db").toString()
    private val runtimes = ArrayList<SharedRuntime>()

    /** A tenant no other test uses. Runtimes that should share work must be given the same one. */
    val tenant = "e2e-" + UUID.randomUUID()

    /** Builds a runtime called [name] on the shared database. Its scheduler is not started. */
    fun runtime(
        name: String,
        tenant: String = this.tenant,
        customize: (SkipperConfig) -> Unit = {},
    ): SharedRuntime {
        val deps = TestRuntime()
        deps.config.tenant = tenant
        deps.config.workflowStore = SqliteWorkflowStore.Factory(databasePath)
        deps.config.scheduler = SqliteScheduler.Factory(databasePath)
        deps.config.featureGate = ComponentFactory { InMemoryFeatureGate() }
        deps.config.knobs = ComponentFactory { InMemoryKnobs() }
        customize(deps.config)
        deps.addBinding(RuntimeName::class.java, RuntimeName(name))
        return SharedRuntime(name, deps).also { runtimes.add(it) }
    }

    /**
     * Stops every runtime and waits for its threads to end, so nothing is still writing to the
     * database file when the test's temporary directory is deleted.
     */
    fun shutDown() {
        runtimes.forEach { it.manager.forceStop() }
        runtimes.forEach { it.awaitThreadsEnd() }
    }
}

/** One runtime of a [SharedDatabaseRuntimes], with the parts the tests drive. */
class SharedRuntime(
    val name: String,
    private val deps: TestRuntime,
) {
    val config: SkipperConfig = deps.config
    val engine: SkipperEngine = deps.skipperEngine
    val store: WorkflowStore = deps.workflowStore
    val scheduler: Scheduler = deps.scheduler
    val manager: SkipperSchedulerManager = deps.schedulerManager
    val workflowFactory: IWorkflowFactory = deps.workflowFactory

    fun startScheduler() = manager.start()

    /**
     * Starts a new workflow. By default it is only persisted and left for a scheduler to fetch, like
     * `runAsync()` on the factory. With [inMemory] this runtime runs it straight away, holding the
     * lease on its task, which is what a plain factory call does.
     */
    fun start(
        workflowClass: Class<out Workflow>,
        method: String,
        workflowId: String,
        input: Any? = workflowId,
        inMemory: Boolean = false,
    ) {
        engine.startWorkflow(
            RunRequest.builder()
                .workflowId(workflowId)
                .workflowClass(workflowClass)
                .workflowMethod(method)
                .input(input)
                .requestContext(TestRequestContext.builder().build())
                .extraRequestData(ExtraRequestData())
                .runAsync(!inMemory)
                .build(),
        )
    }

    fun helper(workflowId: String) = TestHelper(engine, scheduler, workflowId)

    fun statusOf(workflowId: String): WorkflowInstance.Status = store.getWorkflow(workflowId).get().status

    internal fun awaitThreadsEnd() {
        config.mainThreadPool.awaitTermination(10, TimeUnit.SECONDS)
        config.taskHandlerThreadPool.awaitTermination(10, TimeUnit.SECONDS)
    }
}

/** The value a finished workflow returned, whether its method returns it directly or in a future. */
fun resultOf(instance: WorkflowInstance): Any? {
    val result = instance.result.get(10, TimeUnit.SECONDS)
    return if (result is CompletableFuture<*>) result.get(10, TimeUnit.SECONDS) else result
}
