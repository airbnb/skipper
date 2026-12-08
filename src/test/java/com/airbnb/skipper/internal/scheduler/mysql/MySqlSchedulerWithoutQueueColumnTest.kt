package com.airbnb.skipper.internal.scheduler.mysql

import com.airbnb.skipper.internal.scheduler.FairShareFetcher
import com.airbnb.skipper.internal.scheduler.ScheduleRequest
import com.airbnb.skipper.internal.scheduler.Scheduler
import com.airbnb.skipper.internal.scheduler.Task
import com.airbnb.skipper.internal.storage.mysql.MySqlWorkflowStore
import com.airbnb.skipper.testutils.MySqlTestSetupExtension
import com.airbnb.skipper.testutils.TestRuntime
import com.mysql.jdbc.jdbc2.optional.MysqlDataSource
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mariadb.jdbc.MariaDbDataSource

/** The scheduler on a table that has not had migration V9, so has no `queue_name` column. */
@ExtendWith(MySqlTestSetupExtension::class)
class MySqlSchedulerWithoutQueueColumnTest {
    private val dataSource = MySqlTestSetupExtension.DB_DATA_SOURCE!!
    private val clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC)

    @Test
    fun tasksAreScheduledAndReadInTheDefaultQueue() {
        val scheduler = schedulerAt("noqueue_rw_", target = "8")

        val scheduled = scheduler.schedule(request("a", queue = "orders"))

        assertThat(scheduled.queue).isEqualTo(Task.DEFAULT_QUEUE)
        assertThat(scheduler.getTask<String>("a").get().queue).isEqualTo(Task.DEFAULT_QUEUE)
        // Overwriting an existing task reads it back first, then updates it.
        assertThat(scheduler.schedule(request("a", queue = "other")).queue).isEqualTo(Task.DEFAULT_QUEUE)
    }

    @Test
    fun fetchesAreNotKeptToAQueue() {
        val scheduler = schedulerAt("noqueue_fetch_", target = "8")
        scheduler.schedule(request("a", queue = "orders"))
        scheduler.schedule(request("b", queue = "refunds"))
        scheduler.schedule(request("c", queue = "refunds"))

        assertThat(scheduler.dueQueues()).isEmpty()
        val fetched = scheduler.fetch<String>(1, null, "orders").appendAll(scheduler.fetch(10))
        assertThat(fetched.map { it.id }).containsExactlyInAnyOrder("a", "b", "c")
        assertThat(fetched.map { it.queue }.distinct()).containsExactly(Task.DEFAULT_QUEUE)
    }

    @Test
    fun aFairShareFetchIsOnePlainFetch() {
        val scheduler = schedulerAt("noqueue_fair_", target = "8")
        scheduler.schedule(request("a", queue = "orders"))
        scheduler.schedule(request("b", queue = "refunds"))

        val fetched = FairShareFetcher(scheduler, emptyMap()).fetch(10, null)

        assertThat(fetched.map { it.id }).containsExactlyInAnyOrder("a", "b")
    }

    @Test
    fun queuesAreKeptOnceTheMigrationIsAppliedAndTheSchedulerRestarted() {
        val prefix = "noqueue_upgrade_"
        val before = schedulerAt(prefix, target = "8")
        before.schedule(request("old", queue = "orders"))

        val after = schedulerAt(prefix, target = "9")
        after.schedule(request("new", queue = "orders"))

        // The process that started before the migration keeps working against the migrated table.
        assertThat(before.schedule(request("late", queue = "orders")).queue).isEqualTo(Task.DEFAULT_QUEUE)
        assertThat(after.getTask<String>("old").get().queue).isEqualTo(Task.DEFAULT_QUEUE)
        assertThat(after.getTask<String>("late").get().queue).isEqualTo(Task.DEFAULT_QUEUE)
        assertThat(after.getTask<String>("new").get().queue).isEqualTo("orders")
        assertThat(after.dueQueues()).containsExactlyInAnyOrder(Task.DEFAULT_QUEUE, "orders")
        assertThat(after.fetch<String>(10, null, "orders").map { it.id }).containsExactly("new")
    }

    private fun request(
        id: String,
        queue: String,
    ): ScheduleRequest<String> = ScheduleRequest.builder<String>().id(id).payload("p").type(Task.Type.WORKFLOW).dedupToken(id).queue(queue).build()

    /** A new scheduler, as a process start makes it, on tables under [prefix] migrated up to [target]. */
    private fun schedulerAt(
        prefix: String,
        target: String,
    ): Scheduler {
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

        val deps = TestRuntime()
        deps.setClock(clock)
        // Two schedulers of one test are two starts of the same service, so they share its tasks.
        deps.config.tenant = TENANT
        deps.config.tablePrefix = prefix
        deps.config.mySqlDataSource = dataSource
        deps.config.workflowStore = MySqlWorkflowStore.Factory()
        deps.config.scheduler = MySqlScheduler.Factory()
        return deps.scheduler
    }

    companion object {
        private const val TENANT = "tenant"
    }
}
