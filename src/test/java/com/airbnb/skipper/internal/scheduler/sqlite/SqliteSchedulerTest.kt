package com.airbnb.skipper.internal.scheduler.sqlite

import com.airbnb.skipper.internal.cluster.BucketPartitioner
import com.airbnb.skipper.internal.cluster.BucketRange
import com.airbnb.skipper.internal.scheduler.BaseSchedulerTest
import com.airbnb.skipper.internal.scheduler.ScheduleRequest
import com.airbnb.skipper.internal.scheduler.Scheduler
import com.airbnb.skipper.internal.scheduler.Task
import com.airbnb.skipper.internal.storage.JdbcTransactionManager
import com.airbnb.skipper.internal.storage.sqlite.SqliteWorkflowStore
import com.airbnb.skipper.testutils.SqliteTestSetupExtension
import com.airbnb.skipper.testutils.TestRuntime
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.mockito.kotlin.whenever

@ExtendWith(SqliteTestSetupExtension::class)
class SqliteSchedulerTest : BaseSchedulerTest() {
    private lateinit var scheduler: Scheduler

    @BeforeEach
    fun setUp() {
        val deps = TestRuntime()
        deps.setClock(mockClock)
        deps.config.schedulerTaskLeaseDuration = leaseDuration
        deps.config.sqliteDataSource = SqliteTestSetupExtension.DB_DATA_SOURCE
        deps.config.workflowStore = SqliteWorkflowStore.Factory()
        deps.config.scheduler = SqliteScheduler.Factory()
        scheduler = deps.scheduler
    }

    @Test
    fun partitionedFetchFillsBatchWhenMostReadyTasksAreOutsideTheRange() {
        whenever(mockClock.instant()).thenReturn(Instant.EPOCH)
        val partitioner = BucketPartitioner()
        val range = BucketRange(100, 101)
        val ids = generateSequence(0) { it + 1 }.map { "workflow-é-$it" }
        val inRange = ids.filter { range.contains(partitioner.hashToBucket(it)) }.take(5).toSet()
        val outsideRange = ids.filterNot { range.contains(partitioner.hashToBucket(it)) }.take(500)
        for (id in outsideRange + inRange.asSequence()) {
            scheduler.schedule(
                ScheduleRequest.builder<String>()
                    .id(id)
                    .type(Task.Type.WORKFLOW)
                    .dedupToken(id)
                    .payload(id)
                    .build(),
            )
        }

        assertEquals(0, scheduler.fetch<String>(0, range).size())
        assertEquals(0, scheduler.fetch<String>(5, BucketRange(100, 100)).size())
        val leased = scheduler.fetch<String>(5, range)
        assertEquals(inRange, leased.toJavaList().map { it.id }.toSet())
        assertEquals(0, scheduler.fetch<String>(5, range).size(), "leased tasks are no longer due")
        assertEquals(5, scheduler.fetch<String>(5).size(), "tasks outside the range remain ready")
        whenever(mockClock.instant()).thenReturn(Instant.EPOCH.plus(leaseDuration))
        val reclaimed = scheduler.fetch<String>(5, range).toJavaList()
        assertEquals(inRange, reclaimed.map { it.id }.toSet(), "expired indexed leases are ready again")
        assertEquals(setOf(3), reclaimed.map { it.version }.toSet())
    }

    @Test
    fun upgradedSchedulerLeasesIndexedTasksAndTasksFromOldWriters(
        @TempDir dir: Path
    ) {
        val legacyMigrations = Files.createDirectory(dir.resolve("legacy-migrations"))
        for (migration in listOf("V1__genesis.sql", "V2__add_cluster_members.sql", "V3__add_parent_workflow_id_index.sql")) {
            javaClass.getResourceAsStream("/db/sqlite/$migration")!!.use { stream ->
                Files.copy(stream, legacyMigrations.resolve(migration))
            }
        }
        val source = JdbcTransactionManager.SqliteFactory.fileDataSource(dir.resolve("upgrade.db").toString())
        val oldFlyway = Flyway().apply {
            setDataSource(source)
            setLocations("filesystem:$legacyMigrations")
            setPlaceholders(mapOf("tablePrefix" to "custom_"))
        }
        val partitioner = BucketPartitioner()
        val partition = BucketRange(100, 200)
        val matching = generateSequence(0) { it + 1 }.map { "upgrade-é-$it" }
            .filter { partition.contains(partitioner.hashToBucket(it)) }.take(6).toList()
        val (beforeUpgrade, oldWriter, expired, future, active) = matching
        val indexed = matching.last()

        fun insertAsOldWriter(
            id: String,
            runAfter: Long,
            status: Task.Status,
            owner: String = "upgrade"
        ) {
            source.connection.use { conn ->
                conn.prepareStatement(
                    "INSERT INTO custom_scheduler_tasks " +
                        "(task_id, owner, run_after, payload, type, dedup_token, status, version, created_at, updated_at) " +
                        "VALUES (?, ?, ?, 'null', 'WORKFLOW', ?, ?, 1, 0, 0)",
                ).use { ps ->
                    ps.setString(1, id)
                    ps.setString(2, owner)
                    ps.setLong(3, runAfter)
                    ps.setString(4, id)
                    ps.setString(5, status.name)
                    ps.executeUpdate()
                }
            }
        }

        oldFlyway.migrate()
        insertAsOldWriter(beforeUpgrade, 0, Task.Status.PENDING)
        whenever(mockClock.instant()).thenReturn(Instant.ofEpochMilli(10))
        val upgraded = TestRuntime().apply {
            setClock(mockClock)
            config.tenant = "upgrade"
            config.tablePrefix = "custom_"
            config.sqliteDataSource = source
        }.scheduler
        oldFlyway.migrate()
        insertAsOldWriter(oldWriter, 5, Task.Status.PENDING)
        insertAsOldWriter(expired, 10, Task.Status.RUNNING)
        insertAsOldWriter(future, 11, Task.Status.PENDING)
        insertAsOldWriter(active, 100, Task.Status.RUNNING)
        insertAsOldWriter(beforeUpgrade, 0, Task.Status.PENDING, "other")
        val outsideRange = generateSequence(0) { it + 1 }.map { "outside-$it" }
            .first { !partition.contains(partitioner.hashToBucket(it)) }
        insertAsOldWriter(outsideRange, 0, Task.Status.PENDING)
        upgraded.schedule(
            ScheduleRequest.builder<String>().id(indexed).type(Task.Type.WORKFLOW)
                .dedupToken(indexed).payload(indexed).build(),
        )

        val indexedOutside = generateSequence(0) { it + 1 }.map { "indexed-outside-$it" }
            .first { !partition.contains(partitioner.hashToBucket(it)) }
        upgraded.schedule(
            ScheduleRequest.builder<String>().id(indexedOutside).type(Task.Type.WORKFLOW)
                .dedupToken(indexedOutside).payload(indexedOutside).build(),
        )

        assertEquals(0, upgraded.fetch<String>(-1, partition, "default").size())
        assertEquals(0, upgraded.fetch<String>(5, BucketRange(100, 100), "default").size())
        val batches = (1..3).map { upgraded.fetch<String>(2, partition, "default").toJavaList() }
        assertEquals(listOf(2, 2, 1), batches.map { it.size })
        val leased = batches.flatten()
        assertEquals(setOf(beforeUpgrade, oldWriter, expired, indexed, outsideRange), leased.map { it.id }.toSet())
        assertEquals(setOf(2), leased.map { it.version }.toSet())
        assertEquals(0, upgraded.fetch<String>(5, partition).size())
        assertEquals(Task.Status.PENDING, upgraded.getTask<String>(indexedOutside).get().status)
        source.connection.use { conn ->
            conn.prepareStatement("SELECT task_bucket FROM custom_scheduler_tasks WHERE task_id = ?").use { ps ->
                ps.setString(1, indexed)
                ps.executeQuery().use { rows ->
                    rows.next()
                    assertEquals(partitioner.hashToBucket(indexed), rows.getInt(1))
                }
            }
        }
    }

    override fun scheduler(): Scheduler = scheduler
}
