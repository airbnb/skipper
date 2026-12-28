package com.airbnb.skipper.internal.storage.sqlite

import com.airbnb.skipper.ComponentFactory
import com.airbnb.skipper.Metrics
import com.airbnb.skipper.SkipperConfig
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.internal.TestUtils
import com.airbnb.skipper.internal.scheduler.sqlite.SqliteScheduler
import com.airbnb.skipper.internal.serde.Serde
import com.airbnb.skipper.internal.serde.SimplePojoSerde
import com.airbnb.skipper.internal.storage.BaseWorkflowStoreTest
import com.airbnb.skipper.internal.storage.JdbcTransactionManager
import com.airbnb.skipper.internal.storage.WorkflowCreationRequest
import com.airbnb.skipper.internal.storage.WorkflowSearchFilter
import com.airbnb.skipper.internal.storage.WorkflowStore
import com.airbnb.skipper.testutils.SqliteTestSetupExtension
import com.airbnb.skipper.testutils.TestRuntime
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.sqlite.SQLiteDataSource

/**
 * Runs the full [BaseWorkflowStoreTest] suite against the SQLite-backed [WorkflowStore], swapping
 * the server-backed JDBC types for their SQLite analogues.
 *
 * This backend needs **no external infrastructure**: [SqliteTestSetupExtension] owns a shared,
 * named in-memory SQLite database (held alive by a keep-alive connection) and exposes it as
 * [SqliteTestSetupExtension.DB_DATA_SOURCE]. That single DataSource is the one database that the
 * runtime-built store ([SqliteWorkflowStore.Factory]), the directly-constructed
 * [JdbcTransactionManager], and the `createWorkflowStore(owner)` stores all talk to.
 *
 * Sharing across owners comes from that **common DataSource**, not from reusing a single
 * transaction-manager instance: [createWorkflowStore] builds a fresh [SqliteWorkflowStore] but
 * hands it the [transactionManager] that wraps [SqliteTestSetupExtension.DB_DATA_SOURCE], so a
 * second owner (e.g. `"test-owner2"`) sees the same in-memory database — this is what lets
 * `BaseWorkflowStoreTest`'s multi-owner case pass.
 *
 * Note: `BaseWorkflowStoreTest.TEST_REQUEST_CONTEXT_SERDE` provides the round-trip behaviour; this
 * test deliberately does not import any Airbnb-specific serde to keep the OSS storage suite
 * self-contained.
 */
@ExtendWith(SqliteTestSetupExtension::class)
class SqliteWorkflowStoreTest : BaseWorkflowStoreTest() {
    private lateinit var workflowStore: WorkflowStore
    private lateinit var transactionManager: JdbcTransactionManager
    private lateinit var metrics: Metrics
    private lateinit var serde: Serde
    private lateinit var simplePojoSerde: SimplePojoSerde
    private lateinit var clock: Clock

    @BeforeEach
    fun setUp() {
        val deps = TestRuntime()
        deps.config.sqliteDataSource = SqliteTestSetupExtension.DB_DATA_SOURCE
        deps.config.workflowStore = SqliteWorkflowStore.Factory()
        deps.config.scheduler = SqliteScheduler.Factory()
        // Override the runtime's default serde so the OSS storage round-trip uses a payload-
        // agnostic String <-> bytes serde (defined in BaseWorkflowStoreTest) instead of any
        // Airbnb-specific encoding.
        deps.config.requestContextSerde = ComponentFactory { TEST_REQUEST_CONTEXT_SERDE }

        val runtime = deps.runtime
        workflowStore = runtime.workflowStore.get()
        metrics = runtime.metrics.get()
        serde = runtime.serde.get()
        simplePojoSerde = SimplePojoSerde()
        clock = deps.clock
        transactionManager = JdbcTransactionManager.SqliteFactory().create(deps.config)
    }

    @Test
    fun workflowSearchCanPageWithoutSorting(
        @TempDir directory: Path
    ) {
        val dataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:${directory.resolve("pagination.db")}" }
        val createdAt = Instant.ofEpochMilli(2000)

        fun storeFor(owner: String): WorkflowStore =
            TestRuntime().apply {
                setClock(Clock.fixed(createdAt, ZoneOffset.UTC))
                config.sqliteDataSource = dataSource
                config.tablePrefix = "custom_"
                config.tenant = owner
                config.requestContextSerde = ComponentFactory { TEST_REQUEST_CONTEXT_SERDE }
            }.runtime.workflowStore.get()

        val store = storeFor("owner")
        val request = WorkflowCreationRequest.builder()
            .workflowClass(Workflow::class.java)
            .workflowMethod("execute")
            .input("test")
            .requestContext("test")
            .extraRequestData(TestUtils.EXTRA_REQUEST_DATA)
            .parentWorkflowId("parent")
        for (id in listOf("a", "c", "b")) {
            store.createWorkflow(request.workflowId(id).build())
        }
        store.createWorkflow(request.workflowId("y").parentWorkflowId("different").build())
        storeFor("other").createWorkflow(request.workflowId("z").parentWorkflowId("parent").build())

        val filter = WorkflowSearchFilter.builder().statuses(listOf(WorkflowInstance.Status.RUNNING)).parentWorkflowId("")
        val first = store.findWorkflows(filter.build(), 2)
        val cursor = WorkflowSearchFilter.Cursor(createdAt, first.last().workflowId)
        assertEquals(listOf("y", "c"), first.map { it.workflowId }.toJavaList())
        assertEquals(listOf("b", "a"), store.findWorkflows(filter.cursor(cursor).build(), 2).map { it.workflowId }.toJavaList())
        assertEquals(listOf("b", "a"), store.findWorkflows(filter.parentWorkflowId("parent").build(), 2).map { it.workflowId }.toJavaList())

        val plan = dataSource.connection.use { conn ->
            conn.createStatement().use { statement ->
                statement.executeQuery(
                    "EXPLAIN QUERY PLAN SELECT * FROM custom_workflow_instances WHERE owner = 'owner' " +
                        "AND (created_at, workflow_id) < (2000, 'c') ORDER BY created_at DESC, workflow_id DESC LIMIT 2"
                ).use { rows ->
                    buildList {
                        while (rows.next()) add(rows.getString("detail"))
                    }
                }
            }
        }
        assertFalse(plan.any { it.contains("USE TEMP B-TREE") }, plan.toString())
    }

    override fun workflowStore(): WorkflowStore {
        return workflowStore
    }

    override fun createWorkflowStore(owner: String): WorkflowStore = createWorkflowStore(owner, SkipperConfig.DEFAULT_TABLE_PREFIX)

    override fun createWorkflowStore(
        owner: String,
        tablePrefix: String
    ): WorkflowStore {
        return SqliteWorkflowStore(
            transactionManager,
            metrics,
            serde,
            simplePojoSerde,
            TEST_REQUEST_CONTEXT_SERDE,
            clock,
            owner,
            tablePrefix
        )
    }
}
