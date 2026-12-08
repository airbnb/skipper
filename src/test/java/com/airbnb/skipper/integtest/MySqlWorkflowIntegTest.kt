package com.airbnb.skipper.integtest

import com.airbnb.skipper.internal.scheduler.mysql.MySqlScheduler
import com.airbnb.skipper.internal.storage.mysql.MySqlWorkflowStore
import com.airbnb.skipper.testutils.MySqlTestSetupExtension
import com.airbnb.skipper.testutils.TestRuntime
import org.junit.jupiter.api.extension.ExtendWith

/**
 * Runs the full workflow integration suite against the MySQL store and scheduler.
 *
 * [MySqlTestSetupExtension] starts one embedded MySQL-compatible database for the test run, applies
 * the migrations and empties the tables before each test. Each test's runtime points its store and
 * scheduler at that database, so the same scenarios [SqliteWorkflowIntegTest] runs on SQLite
 * (compensation, checkpointing, timeouts, cancellation, signals, request-context propagation) run
 * here on the MySQL queries.
 */
@ExtendWith(MySqlTestSetupExtension::class)
class MySqlWorkflowIntegTest : BaseWorkflowIntegTest() {
    override fun createTestRuntime(): TestRuntime {
        val deps = TestRuntime()
        deps.config.mySqlDataSource = MySqlTestSetupExtension.DB_DATA_SOURCE
        deps.config.workflowStore = MySqlWorkflowStore.Factory()
        deps.config.scheduler = MySqlScheduler.Factory()
        return deps
    }
}
