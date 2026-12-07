package com.airbnb.skipper.internal.storage.mysql

import com.airbnb.skipper.Actions
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.internal.CheckpointTag
import com.airbnb.skipper.internal.TestUtils
import com.airbnb.skipper.internal.api.ActionCheckpoint
import com.airbnb.skipper.internal.api.PersistedSignal
import com.airbnb.skipper.internal.scheduler.ScheduleRequest
import com.airbnb.skipper.internal.scheduler.Task
import com.airbnb.skipper.internal.scheduler.mysql.MySqlScheduler
import com.airbnb.skipper.internal.storage.WorkflowCreationRequest
import com.airbnb.skipper.internal.storage.WorkflowUpdateRequest
import com.airbnb.skipper.testutils.MySqlTestSetupExtension
import com.airbnb.skipper.testutils.TestRequestContext
import com.airbnb.skipper.testutils.TestRuntime
import io.vavr.collection.HashMap
import io.vavr.control.Either
import java.time.Instant
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith

/** Values of 2 MB, far past the 64 KB that a text column holds, are stored and read back whole. */
@ExtendWith(MySqlTestSetupExtension::class)
class MySqlLargeValueTest {
    @Test
    fun twoMegabyteValuesRoundTrip() {
        val deps = TestRuntime()
        deps.config.mySqlDataSource = MySqlTestSetupExtension.DB_DATA_SOURCE
        deps.config.workflowStore = MySqlWorkflowStore.Factory()
        deps.config.scheduler = MySqlScheduler.Factory()
        val store = deps.workflowStore

        val created =
            store.createWorkflow(
                WorkflowCreationRequest.builder()
                    .workflowClass(Workflow::class.java)
                    .workflowId(WORKFLOW_ID)
                    .workflowMethod("execute")
                    .input(LARGE)
                    .requestContext(TestRequestContext.builder().userId("User-1").build())
                    .extraRequestData(TestUtils.EXTRA_REQUEST_DATA)
                    .build()
            )
        store.updateWorkflow(
            WorkflowUpdateRequest.builder()
                .workflowInstance(created)
                .newStatus(WorkflowInstance.Status.WAITING)
                .newState(HashMap.of("field", LARGE))
                .build()
        )
        store.storeActionCheckpoints(
            WORKFLOW_ID,
            io.vavr.collection.List.of(
                ActionCheckpoint.builder()
                    .checkpointTag(
                        CheckpointTag.builder()
                            .workflowId(WORKFLOW_ID)
                            .actionClass(Actions::class.java)
                            .actionMethod("doAction")
                            .iteration(1L)
                            .build()
                    )
                    .executionStartTime(Instant.EPOCH)
                    .result(Either.right(LARGE))
                    .isTransient(false)
                    .build()
            )
        )
        val signal =
            store.persistSignal(
                PersistedSignal(
                    WORKFLOW_ID,
                    "doSignal",
                    PersistedSignal.Status.PENDING,
                    LARGE,
                    TestRequestContext.builder().userId("User-1").build()
                )
            )
        deps.scheduler.schedule(
            ScheduleRequest.builder<String>()
                .id("Task-1")
                .payload(LARGE)
                .type(Task.Type.WORKFLOW)
                .dedupToken("Task-1")
                .runAfter(null)
                .build()
        )

        val workflow = store.getWorkflow(WORKFLOW_ID).get()
        assertThat(workflow.input).isEqualTo(LARGE)
        assertThat(workflow.state.get("field").get()).isEqualTo(LARGE)
        assertThat(store.getActionCheckpoints(WORKFLOW_ID).single().result.get()).isEqualTo(LARGE)
        assertThat(store.getPersistedSignal(WORKFLOW_ID, signal.id!!).get().input).isEqualTo(LARGE)
        assertThat(deps.scheduler.getTask<String>("Task-1").get().payload).isEqualTo(LARGE)
    }

    companion object {
        private const val WORKFLOW_ID = "Workflow-1"
        private val LARGE = "x".repeat(2 * 1024 * 1024)
    }
}
