package com.airbnb.skipper.internal.cluster.jdbc

import com.airbnb.skipper.internal.cluster.BucketPartitioner
import com.airbnb.skipper.internal.scheduler.ScheduleRequest
import com.airbnb.skipper.internal.scheduler.Scheduler
import com.airbnb.skipper.internal.scheduler.Task
import com.airbnb.skipper.internal.storage.JdbcTransactionManager
import com.airbnb.skipper.testutils.TestRuntime
import io.vavr.collection.List
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

class SqlitePartitionLeaseRecoveryTest {
    @Test
    fun survivorCanFetchQueuedWorkBeforeTheDepartedWorkersLeaseExpires(
        @TempDir dir: Path,
    ) {
        val source = JdbcTransactionManager.SqliteFactory.fileDataSource(dir.resolve("recovery.db").toString())
        val clock = mock<Clock>()
        val initial = Instant.EPOCH
        whenever(clock.instant()).thenReturn(initial)
        val leaseDuration = Duration.ofSeconds(75)

        fun worker(name: String) =
            TestRuntime().apply {
                setClock(clock)
                config.tenant = "partition-recovery"
                config.sqliteDataSource = source
                config.clusterMembershipManager = JdbcClusterMembershipManager.SqliteFactory()
                config.clusterMemberName = name
                config.clusterHeartBeatInterval = Duration.ofMinutes(5)
                config.schedulerTaskLeaseDuration = leaseDuration
            }

        fun Scheduler.scheduleTask(id: String) =
            schedule(
                ScheduleRequest.builder<String>().id(id).type(Task.Type.WORKFLOW).dedupToken(id).payload(id).build(),
            )

        val departing = worker("b")
        val departingMembership = departing.runtime.clusterMembershipManager.get()
        val survivor = worker("a")
        val survivorMembership = survivor.runtime.clusterMembershipManager.get()
        val partitioner = BucketPartitioner()
        val both = List.of("a", "b")
        val departedRange = partitioner.getBucketRangeForMember("b", both)
        val (leasedId, queuedId) = generateSequence(0) { it + 1 }.map { "task-$it" }
            .filter { departedRange.contains(partitioner.hashToBucket(it)) }.take(2).toList()

        departingMembership.start()
        try {
            departing.scheduler.scheduleTask(leasedId)
            val initialLease = departing.scheduler.fetch<String>(1, departedRange).single()
            departing.scheduler.scheduleTask(queuedId)

            // Advance past the crash without refreshing b's heartbeat or releasing its lease.
            whenever(clock.instant()).thenReturn(initial.plusSeconds(59))
            survivorMembership.start()
            try {
                fun fetchAsSurvivor(): List<Task<String>> {
                    survivorMembership.refreshMembershipCache()
                    val range = partitioner.getBucketRangeForMember("a", survivorMembership.activeMemberIds)
                    return survivor.scheduler.fetch(5, range)
                }

                assertEquals(both, survivorMembership.activeMemberIds)
                assertEquals(List.empty<Task<String>>(), fetchAsSurvivor())

                whenever(clock.instant()).thenReturn(initial.plusSeconds(61))
                val queued = fetchAsSurvivor().single()
                assertEquals(List.of("a"), survivorMembership.activeMemberIds)
                assertEquals(queuedId, queued.id)
                survivor.scheduler.remove(queued)
                val stillLeased = survivor.scheduler.getTask<String>(leasedId).get()
                assertEquals(initialLease.runAfter, stillLeased.runAfter)
                assertEquals(initialLease.version, stillLeased.version)
                assertEquals(List.empty<Task<String>>(), fetchAsSurvivor())

                whenever(clock.instant()).thenReturn(initialLease.runAfter)
                val reclaimed = fetchAsSurvivor().single()
                assertEquals(leasedId, reclaimed.id)
                assertEquals(initialLease.version + 1, reclaimed.version)
                survivor.scheduler.remove(reclaimed)
                assertEquals(0L, survivor.scheduler.realSize())
            } finally {
                survivorMembership.stop()
            }
        } finally {
            departingMembership.stop()
        }
    }
}
