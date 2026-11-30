package com.airbnb.skipper.internal

import com.airbnb.skipper.FeatureGate
import com.airbnb.skipper.internal.cluster.BucketPartitioner
import com.airbnb.skipper.internal.cluster.BucketRange
import com.airbnb.skipper.internal.cluster.ClusterMembershipManager
import com.airbnb.skipper.internal.scheduler.Scheduler
import com.airbnb.skipper.internal.scheduler.Task
import com.airbnb.skipper.internal.testutils.inactiveCancelWatcher
import com.airbnb.skipper.testutils.TestRuntime
import io.vavr.collection.HashMap
import io.vavr.collection.List
import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/** Which path a fetch of [SkipperSchedulerManager] takes for each value of the fair share gate. */
class SkipperSchedulerManagerFairShareFetchTest {
    private val scheduler = mock<Scheduler>()
    private val featureGate = mock<FeatureGate>()
    private val membership = mock<ClusterMembershipManager>()
    private val partition: BucketRange = BucketPartitioner().getBucketRangeForMember(MEMBER, List.of(MEMBER))

    @Test
    fun testGateOffIsOnePlainFetch() {
        gates(fairShare = false, partitioning = false)
        whenever(scheduler.fetch<Any>(SLOTS)).thenReturn(List.of(task("t", "a")))

        assertEquals(1, manager().fetchTasksWithOptionalPartitioning(SLOTS).size())
        verify(scheduler, never()).dueQueues()
        verify(scheduler, never()).fetch<Any>(any(), anyOrNull(), any())
    }

    @Test
    fun testGateOffIsOnePlainFetchOfTheMembersPartition() {
        gates(fairShare = false, partitioning = true)
        whenever(scheduler.fetch<Any>(SLOTS, partition)).thenReturn(List.of(task("t", "a")))

        assertEquals(1, manager().fetchTasksWithOptionalPartitioning(SLOTS).size())
        verify(scheduler, never()).dueQueues()
        verify(scheduler, never()).fetch<Any>(any(), anyOrNull(), any())
    }

    @Test
    fun testGateOnFetchesEachDueQueue() {
        gates(fairShare = true, partitioning = false)
        whenever(scheduler.dueQueues()).thenReturn(List.of("a", "b"))
        whenever(scheduler.fetch<Any>(any(), anyOrNull(), eq("a"))).thenReturn(threeTasksOf("a"))
        whenever(scheduler.fetch<Any>(any(), anyOrNull(), eq("b"))).thenReturn(threeTasksOf("b"))

        assertEquals(SLOTS, manager().fetchTasksWithOptionalPartitioning(SLOTS).size())
        verify(scheduler).fetch<Any>(any(), eq(null), eq("a"))
        verify(scheduler).fetch<Any>(any(), eq(null), eq("b"))
        verify(scheduler, never()).fetch<Any>(any())
    }

    @Test
    fun testGateOnFetchesEachDueQueueWithinTheMembersPartition() {
        gates(fairShare = true, partitioning = true)
        whenever(scheduler.dueQueues()).thenReturn(List.of("a", "b"))
        whenever(scheduler.fetch<Any>(any(), eq(partition), eq("a"))).thenReturn(threeTasksOf("a"))
        whenever(scheduler.fetch<Any>(any(), eq(partition), eq("b"))).thenReturn(threeTasksOf("b"))

        assertEquals(SLOTS, manager().fetchTasksWithOptionalPartitioning(SLOTS).size())
        verify(scheduler).fetch<Any>(any(), eq(partition), eq("a"))
        verify(scheduler).fetch<Any>(any(), eq(partition), eq("b"))
    }

    @Test
    fun testGateOnFallsBackToNoPartitionWhenThePartitionedFetchFails() {
        gates(fairShare = true, partitioning = true)
        whenever(scheduler.dueQueues()).thenReturn(List.of("a", "b"))
        whenever(scheduler.fetch<Any>(any(), eq(partition), any())).thenThrow(IllegalStateException("store is down"))
        whenever(scheduler.fetch<Any>(any(), eq(null), eq("a"))).thenReturn(threeTasksOf("a"))
        whenever(scheduler.fetch<Any>(any(), eq(null), eq("b"))).thenReturn(threeTasksOf("b"))

        // Nothing was leased within the partition, so the failure reaches the manager, which fetches
        // again with no partition, still one queue at a time.
        assertEquals(SLOTS, manager().fetchTasksWithOptionalPartitioning(SLOTS).size())
        verify(scheduler, times(2)).dueQueues()
        verify(scheduler).fetch<Any>(any(), eq(null), eq("a"))
        verify(scheduler).fetch<Any>(any(), eq(null), eq("b"))
    }

    private fun gates(
        fairShare: Boolean,
        partitioning: Boolean,
    ) {
        whenever(featureGate.isEnabled(FeatureGate.Keys.FAIR_SHARE_FETCH)).thenReturn(fairShare)
        whenever(featureGate.isEnabled(FeatureGate.Keys.TASK_PARTITIONING)).thenReturn(partitioning)
        whenever(membership.isRegistered).thenReturn(true)
        whenever(membership.currentMemberId).thenReturn(MEMBER)
        whenever(membership.activeMemberIds).thenReturn(List.of(MEMBER))
    }

    private fun manager(): SkipperSchedulerManager {
        val deps = TestRuntime()
        return SkipperSchedulerManager(
            deps.schedulerExecutionQueue,
            scheduler,
            mock(),
            mock(),
            HashMap.empty(),
            deps.getRuntime().metrics.get(),
            10,
            Duration.ofMinutes(5),
            deps.leaseRenewalManager,
            featureGate,
            deps.getRuntime().knobs.get(),
            membership,
            BucketPartitioner(),
            Duration.ofSeconds(5),
            inactiveCancelWatcher(),
        )
    }

    private fun threeTasksOf(queue: String): List<Task<Any>> = List.of(task("${queue}1", queue), task("${queue}2", queue), task("${queue}3", queue))

    private fun task(
        id: String,
        queue: String,
    ): Task<Any> =
        Task.builder<Any>()
            .id(id)
            .type(Task.Type.WORKFLOW)
            .dedupToken(id)
            .queue(queue)
            .createdAt(Instant.EPOCH)
            .executionTimeout(Duration.ofSeconds(30))
            .build()

    private companion object {
        private const val MEMBER = "member-1"
        private const val SLOTS = 6
    }
}
