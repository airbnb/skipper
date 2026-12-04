package com.airbnb.skipper.admin

import com.airbnb.skipper.Actions
import com.airbnb.skipper.Execute
import com.airbnb.skipper.SkipperConfig
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowMethod
import com.airbnb.skipper.factory.SkipperRuntime
import com.fasterxml.jackson.databind.ObjectMapper
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A workflow running an action after a wait keeps WAITING as its stored status, while its
 * workflow task is RUNNING with a lease that has not expired. The admin UI reads that task to
 * show the workflow as running.
 */
class AdminRunningAfterWaitTest {
    open class WaitThenWorkWorkflow : Workflow() {
        private val actions = actions(SlowActions::class.java)

        @WorkflowMethod
        open fun run(): CompletableFuture<String> {
            sleep(Duration.ofMillis(100))
            return CompletableFuture.completedFuture(actions.work())
        }
    }

    open class SlowActions : Actions() {
        @Execute
        open fun work(): String {
            started.countDown()
            check(release.await(30, TimeUnit.SECONDS)) { "test never released the action" }
            return "done"
        }

        companion object {
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
        }
    }

    @Test
    fun aWorkflowRunningAfterAWaitReadsWaitingWithItsTaskLeased() {
        val runtime = SkipperRuntime(SkipperConfig.forService("admin-running-after-wait-test"))
        runtime.skipperSchedulerManager.get().start()
        try {
            runtime.workflowFactory.get().invoke(WaitThenWorkWorkflow::class.java, WORKFLOW_ID).run()
            assertTrue(SlowActions.started.await(30, TimeUnit.SECONDS), "the action never started")

            val detail = ObjectMapper().readTree(runtime.adminResource.get().getWorkflowInstance(WORKFLOW_ID).entity as String)
            assertEquals("WAITING", detail["instance"]["status"].asText(), detail.toString())
            val task = detail["tasks"].single { it["type"].asText() == "WORKFLOW" }
            assertEquals("RUNNING", task["status"].asText(), task.toString())
            assertTrue(Instant.parse(task["run_after"].asText()).isAfter(Instant.now()), task.toString())
        } finally {
            SlowActions.release.countDown()
            runtime.skipperSchedulerManager.get().stop()
        }
    }

    companion object {
        private const val WORKFLOW_ID = "admin-running-after-wait-wf"
    }
}
