package com.airbnb.skipper.internal.storage.mysql

import com.airbnb.skipper.Actions
import com.airbnb.skipper.NoOpMetrics
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.internal.CheckpointTag
import com.airbnb.skipper.internal.TestUtils
import com.airbnb.skipper.internal.api.ActionCheckpoint
import com.airbnb.skipper.internal.api.PersistedSignal
import com.airbnb.skipper.internal.cluster.jdbc.JdbcClusterMembershipManager
import com.airbnb.skipper.internal.scheduler.Task
import com.airbnb.skipper.internal.scheduler.mysql.MySqlScheduler
import com.airbnb.skipper.internal.storage.JdbcTransactionManager
import com.airbnb.skipper.internal.storage.TimerCreationRequest
import com.airbnb.skipper.internal.storage.WorkflowCreationRequest
import com.airbnb.skipper.testutils.MySqlTestSetupExtension
import com.airbnb.skipper.testutils.TestRequestContext
import com.airbnb.skipper.testutils.TestRuntime
import com.mysql.jdbc.jdbc2.optional.MysqlDataSource
import io.vavr.control.Either
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.FlywayException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.mariadb.jdbc.MariaDbDataSource

/** Migration V8 on tables that already hold rows, as an existing deployment runs it. */
@ExtendWith(MySqlTestSetupExtension::class)
class MySqlUtf8mb4UpgradeTest {
    private val dataSource = MySqlTestSetupExtension.DB_DATA_SOURCE!!
    private val clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC)

    @Test
    fun rowsWrittenBeforeV8ReadTheSameAfterIt() {
        val prefix = "upgrade_"
        migrate(prefix, target = "7")
        val deps = runtime(prefix)
        val store = deps.workflowStore
        val scheduler = deps.scheduler

        store.createWorkflow(
            WorkflowCreationRequest.builder()
                .workflowClass(Workflow::class.java)
                .workflowId(WORKFLOW_ID)
                .workflowMethod("execute")
                .input(TEXT)
                .requestContext(TestRequestContext.builder().userId("User-1").build())
                .extraRequestData(TestUtils.EXTRA_REQUEST_DATA)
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
                    .result(Either.right(TEXT))
                    .isTransient(false)
                    .build()
            )
        )
        store.createTimer(
            TimerCreationRequest.builder()
                .workflowId(WORKFLOW_ID)
                .timerId("Timer-1")
                .duration(Duration.ofSeconds(10))
                .expiresAt(Instant.EPOCH.plusSeconds(10))
                .build()
        )
        val signal =
            store.persistSignal(
                PersistedSignal(
                    WORKFLOW_ID,
                    "doSignal",
                    PersistedSignal.Status.PENDING,
                    TEXT,
                    TestRequestContext.builder().userId("User-1").build()
                )
            )
        insertTaskAsWrittenBeforeV9(prefix, deps, "Task-1", TEXT)
        // Stopping a member deletes its row, so it runs until the checks below.
        val member = membershipManager(prefix, "Member-1")
        member.start()

        // Migrate on to V10: this version's scheduler reads the queue column V9 adds, and the rows
        // written above must read back the same after V10 widens their columns.
        migrate(prefix, target = "10")

        assertThat(store.getWorkflow(WORKFLOW_ID).get().input).isEqualTo(TEXT)
        assertThat(store.getActionCheckpoints(WORKFLOW_ID).single().result.get()).isEqualTo(TEXT)
        assertThat(store.getTimer(WORKFLOW_ID, "Timer-1").isDefined).isTrue()
        assertThat(store.getPersistedSignal(WORKFLOW_ID, signal.id!!).get().input).isEqualTo(TEXT)
        assertThat(scheduler.getTask<String>("Task-1").get().payload).isEqualTo(TEXT)
        assertThat(scheduler.getTask<String>("Task-1").get().queue).isEqualTo(Task.DEFAULT_QUEUE)
        assertThat(membershipManager(prefix, "Member-2").activeMemberIds).contains("Member-1")
        member.stop()
    }

    @Test
    fun aMethodNameLongerThan191CharactersStopsV8AndIsKept() {
        val prefix = "overlong_"
        migrate(prefix, target = "7")
        val store = runtime(prefix).workflowStore
        val method = "m".repeat(192)
        store.createWorkflow(
            WorkflowCreationRequest.builder()
                .workflowClass(Workflow::class.java)
                .workflowId(WORKFLOW_ID)
                .workflowMethod(method)
                .input(TEXT)
                .requestContext(TestRequestContext.builder().userId("User-1").build())
                .extraRequestData(TestUtils.EXTRA_REQUEST_DATA)
                .build()
        )

        // This connection runs in strict SQL mode, so V8 fails here rather than cutting the name.
        val failure = assertThrows<FlywayException> { migrate(prefix, target = "8") }
        // The server's error quotes the column as 'workflow_method'; the SQL that Flyway echoes uses backticks.
        assertThat(failure).hasStackTraceContaining("column 'workflow_method'")

        assertThat(store.getWorkflow(WORKFLOW_ID).get().workflowMethod).isEqualTo(method)
    }

    /**
     * Writes a ready task the way a version from before V9 did: with no queue column to fill. This
     * version's scheduler names that column in its insert, so it cannot write to the older table.
     */
    private fun insertTaskAsWrittenBeforeV9(
        prefix: String,
        deps: TestRuntime,
        taskId: String,
        payload: String
    ) {
        val sql =
            "INSERT INTO ${prefix}scheduler_tasks (task_id, owner, run_after, payload, type, dedup_token," +
                " execution_timeout_secs, status, retry_count, should_refresh_payload, version, created_at," +
                " updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
        val now = Timestamp.from(clock.instant())
        dataSource.connection.use { conn ->
            conn.prepareStatement(sql).use { ps ->
                var i = 0
                ps.setString(++i, taskId)
                ps.setString(++i, deps.config.tenant)
                ps.setTimestamp(++i, now)
                ps.setString(++i, deps.config.simplePojoSerde.create(deps.config).serialize(payload))
                ps.setString(++i, Task.Type.WORKFLOW.name)
                ps.setString(++i, taskId)
                ps.setLong(++i, 300)
                ps.setString(++i, Task.Status.PENDING.name)
                ps.setInt(++i, 0)
                ps.setBoolean(++i, true)
                ps.setInt(++i, 1)
                ps.setTimestamp(++i, now)
                ps.setTimestamp(++i, now)
                assertThat(ps.executeUpdate()).isEqualTo(1)
            }
        }
    }

    /** Migrates the tables named with [prefix] up to version [target], tracked in a Flyway history table of their own. */
    private fun migrate(
        prefix: String,
        target: String
    ) {
        // Flyway 5 does not recognise the MariaDB driver, so this connects through the MySQL driver, as MySqlTestSetupExtension does.
        val mysql = MysqlDataSource()
        mysql.setURL((dataSource as MariaDbDataSource).url.replace("jdbc:mariadb:", "jdbc:mysql:"))
        val flyway = Flyway()
        flyway.dataSource = mysql
        flyway.setLocations("classpath:db/migration")
        flyway.placeholders = mapOf("tablePrefix" to prefix)
        flyway.table = prefix + "flyway_history"
        // The schema already holds the shared tables, so the new history starts at version 0 and V1 onwards still run.
        flyway.isBaselineOnMigrate = true
        flyway.setBaselineVersionAsString("0")
        flyway.setTargetAsString(target)
        flyway.migrate()
    }

    private fun runtime(prefix: String): TestRuntime {
        val deps = TestRuntime()
        deps.config.tablePrefix = prefix
        deps.config.mySqlDataSource = dataSource
        deps.config.workflowStore = MySqlWorkflowStore.Factory()
        deps.config.scheduler = MySqlScheduler.Factory()
        return deps
    }

    private fun membershipManager(
        prefix: String,
        memberName: String
    ) = JdbcClusterMembershipManager(
        JdbcTransactionManager(dataSource, Duration.ofSeconds(10)),
        "owner",
        "owner",
        NoOpMetrics.INSTANCE,
        clock,
        Duration.ofMinutes(1),
        memberName,
        prefix,
    )

    companion object {
        private const val WORKFLOW_ID = "Workflow-1"

        /** Non-ASCII text that the 3-byte `utf8` columns of V7 can still store. */
        private const val TEXT = "café ✓"
    }
}
