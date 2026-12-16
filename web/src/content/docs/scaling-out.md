---
title: Scaling Out & Task Partitioning
description: Run several Skipper instances against one database without contention — how cluster membership and bucket partitioning divide the scheduler queue between instances.
section: Guides
order: 18
---

One Skipper instance handles a service's workflows on its own. When you run several instances
against a shared database, each of them polls the same scheduler queue for ready tasks. Leases
keep any task from being processed twice, but the instances still race for the same rows, and the
losers do work for nothing. **Task partitioning** removes that contention: every instance fetches
only the tasks that hash into its own share of the queue.

This page explains how the mechanism works, how to enable it, and how to see it running. It
applies to the MySQL and SQLite backends; a single instance on the embedded default does not need
it.

## How it works

Partitioning has two parts: knowing who is in the cluster, and dividing the queue between them.

**Cluster membership.** Each instance registers itself as a *member* of its tenant's cluster and
heartbeats a row in the `<prefix>cluster_members` table every `clusterHeartBeatInterval`
(10 seconds by default). The live member list is every row heartbeated within the last
60 seconds, sorted by member id. Because every instance reads the same table and sorts the same
way, they all agree on the list without talking to each other.

**Bucket partitioning.** Task IDs are hashed with CRC32 into 1000 buckets, the same hash on every
backend. The 1000 buckets are split evenly across the sorted member list; when they do not divide,
the first members take one extra. Member *n* of *N* owns a contiguous half-open range
`[start, end)`, and its scheduler uses that range to select ready tasks. With
three members the ranges are `[0, 334)`, `[334, 667)` and `[667, 1000)`.

MySQL and SQLite filter by bucket before limiting the fetch. SQLite stores the bucket for newly
scheduled tasks and uses an index to find ready work in each range. During a rolling upgrade,
any worker with a nonempty range can also pick up ready tasks written without a bucket. Workers
can briefly contend for these tasks, and the version check allows only one worker to acquire
each lease.

The total bucket count is fixed at 1000. If a future release changes it, recompute the stored
SQLite buckets for existing tasks before starting workers with the new count. Reducing the
count without this backfill leaves tasks above the new range ineligible for partitioned fetches.

**Membership changes.** The list is recomputed before every fetch from a view refreshed once per
heartbeat interval, so ranges follow the cluster:

- A new instance is in the list as soon as `SkipperRuntime` starts it: its first heartbeat runs
  synchronously, before it fetches anything.
- A gracefully stopped instance deletes its row on `stop()`, and the survivors absorb its range at
  once.
- After a crash, the instance stops heartbeating and drops out once its last heartbeat ages past
  60 seconds and a survivor refreshes its member list. The next poll can then pick up ready,
  unleased tasks from the reassigned range. A task whose lease is still active must also wait
  for that lease to expire before it can be fetched again. The default `schedulerTaskLeaseDuration`
  is eight minutes from the last acquisition or renewal.

During any of these transitions two members may briefly compute overlapping ranges. That is
safe: partitioning only decides *which* tasks an instance looks at, while the per-task lease
still guarantees a task runs once. The cost of overlap is a little contention, never a duplicate
or a lost task.

**Fallbacks.** An instance fetches from the whole queue, exactly as it does without partitioning,
whenever it cannot compute a partition: the `task_partitioning` feature key is off, the instance
is not a registered member, no member is live yet, or its own row is not in the list. So the
feature degrades to today's behavior rather than stalling.

## Enabling it

Two conditions turn partitioning on: the `task_partitioning` feature key, which the default
`FeatureGate` enables, and a cluster-aware membership manager. The default membership manager is
a single-member no-op that never registers, so nothing changes until you opt in.

Apply the `V6__add_cluster_members` MySQL migration along with the others (see
[Storage](/docs/storage/#creating-the-schema)), then configure the JDBC membership manager next
to the MySQL store and scheduler:

```kotlin
val config = SkipperConfig.forService("my-service").apply {
  workflowStore = MySqlWorkflowStore.Factory()
  scheduler = MySqlScheduler.Factory()
  clusterMembershipManager = JdbcClusterMembershipManager.MySqlFactory()
  mySqlDataSource = dataSource
  clusterMemberName = System.getenv("HOSTNAME") // unique per instance; defaults to the hostname
}
```

```java
SkipperConfig config = SkipperConfig.forService("my-service");
config.setWorkflowStore(new MySqlWorkflowStore.Factory());
config.setScheduler(new MySqlScheduler.Factory());
config.setClusterMembershipManager(new JdbcClusterMembershipManager.MySqlFactory());
config.setMySqlDataSource(dataSource);
config.setClusterMemberName(System.getenv("HOSTNAME")); // unique per instance; defaults to the hostname
```

For a file-backed SQLite database shared by several processes on one host, use
`JdbcClusterMembershipManager.SqliteFactory(path)` with the same path as the SQLite store and
scheduler. The SQLite schema is created automatically, migration included.

Three settings matter:

| Setting | Default | Notes |
|---|---|---|
| `clusterMembershipManager` | single-member no-op | Set `JdbcClusterMembershipManager.MySqlFactory()` or `.SqliteFactory(path)`. `SkipperRuntime` rejects a manager that points at a different database than the scheduler. |
| `clusterMemberName` | local hostname | Must be unique among instances sharing a store and tenant. Set it explicitly (pod name, container id) when several instances run on one host, otherwise they collide on one member row and all fetch the same range. |
| `clusterHeartBeatInterval` | 10 s | How often a member heartbeats and refreshes its view of the membership. The 60 s liveness window is fixed. |

Membership is scoped by [`tenant`](/docs/reference/configuration/#tenant-isolation), like every
other row Skipper writes, so deployments sharing a database but using different tenants form
separate clusters.

## Seeing it run

**Admin UI.** The **Cluster** page of the [admin UI](/docs/observability/) lists the live members
with each one's bucket range and share, marks the member that served the request, and states
whether partitioning is active on that instance. When it is not, the page says why the instance is
fetching from the whole queue. The same data is available as JSON from `GET /skipper/admin/cluster`.

**Metrics.** Through the configured [`Metrics`](/docs/observability/#metrics) backend:

| Metric | Meaning |
|---|---|
| `schedulerManager.fetchedTasks{partitioned=true}` | A partitioned fetch ran. If this stays at zero while `schedulerManager.fetchedTasks` grows, partitioning is not active. |
| `schedulerManager.fetchErrors{error=partitioning_fallback}` | A partitioned fetch failed and the instance fell back to the whole queue for that round. |
| `schedulerManager.clusterMemberStartRange` / `clusterMemberEndRange` | Gauges of this member's current `[start, end)` range, tagged with `memberId` and `clusterName`. Both read 0 while the member is absent from the live list. |
| `jdbcClusterMembershipManager.heartbeat` / `getActiveMembers` | Timers for the heartbeat write and the membership read. |
| `sqliteScheduler.leaseLockContention` | SQLite only: a lease attempt skipped because another instance held the table lock. Expected to be low and non-zero under load. |

## Limiting concurrency

The scheduler fetches ready tasks in batches of `scheduler_fetch_count` (default 5). It waits a
second after a fetch that comes back with fewer than 5 tasks, and otherwise fetches again straight
away. Each fetched task starts on its own thread, so on its own nothing stops an
instance from taking on a large backlog all at once. Partitioning makes this more likely: a worker
can fill a fetch from ready tasks in its own range without competing for the rest of the queue.

Set `schedulerMaxConcurrentTasks` to the number of tasks one instance can run at once without
overloading itself or the services its workflows call:

```kotlin
config.schedulerMaxConcurrentTasks = 200
```

The instance then asks only for as many tasks as it has room for, and stops fetching while it is
full. While full it checks again every 100 ms, so slots that free up in the meantime are fetched
together in one batch. With fewer than 5 free slots, a fetch that fills them all is not followed by
the one-second wait. Keep `scheduler_fetch_count` at 5 or more when you set a limit: a smaller
fetch size still waits a second after every fetch, as it does with no limit. A backlog drains at about `instances × schedulerMaxConcurrentTasks ÷ task duration` tasks
per second. The `scheduler_max_concurrent_tasks` knob changes the limit at runtime.

Workflows started in the process run in memory without waiting for a slot, because the caller may
be waiting on the result. They count against the limit, so a burst of them pauses fetching.

A task keeps its slot until its handler finishes, even after the scheduler stops waiting for it at
`schedulerTaskExecutionTimeout`. So when a slow dependency makes runs time out, the instance stops
taking on more work rather than piling new runs on top of the ones still running. A run that never
finishes keeps its slot for as long as the process lives; `admittedTasks` staying above zero while
the instance is idle is the sign of one.

| Metric | Meaning |
|---|---|
| `schedulerManager.admittedTasks` | Gauge of the tasks this instance has taken on and not finished. |
| `schedulerManager.maxConcurrentTasks` | Gauge of the limit in force; 0 means none. |
| `schedulerManager.fetchSkippedAtCapacity` | Counts the fetch loop's checks while the instance is full. The loop checks every 100 ms, so its rate is about 10 per second times the share of time the instance spends full: a measure of time at capacity, not of skipped work. |

## Fair share between workflow classes

Every workflow class is its own queue in the scheduler: its runs, timers, timeouts and
compensations. On each fetch the scheduler looks at which queues have tasks ready and gives each
of them a share of the fetch, instead of taking a random sample of everything that is ready. A
workflow class that suddenly has a million tasks ready therefore cannot keep the tasks of the
other classes from being fetched: it only competes with itself.

By default all classes share equally. Give a class a larger share with a weight, keyed by its
fully qualified class name; a class you do not list has weight 1:

```kotlin
config.schedulerQueueWeights = mapOf(
    "com.example.CheckoutWorkflow" to 10,
    "com.example.ReportBackfillWorkflow" to 1,
)
```

A weight is a share, not an order, so a low weight slows a class down and never stops it:

1. Each fetch is split between the classes with a task ready in proportion to their weights,
   and a class whose part comes to less than one task gets one all the same. With a fetch size of
   10 and weights 10, 1 and 1, the split is 8, 1 and 1. With the default fetch size of 5 and the
   two classes above both flooded, checkout gets 4 tasks of every fetch and the backfill gets 1.
2. When more classes have tasks ready than there are tasks in a fetch, each fetch picks among
   them at random, by weight. Every class has a chance on every fetch, so each is served over a
   few fetches. Raise `scheduler_fetch_count` if you have many workflow classes.
3. A class with nothing ready takes no share, and a class with fewer tasks ready than its share
   leaves the difference to the others, so no part of a fetch goes unused while there is work.

Fair share shapes what is fetched from the scheduler's durable queue. Workflows started in the
process still run in memory straight away and are not held back by it. With
`schedulerMaxConcurrentTasks` set, an instance that is full still stops fetching for every class
until a slot frees up, and that slot is then shared out by the next fetch.

Tasks written before the upgrade are all in one queue named `default`, which shares with the
workflow classes like any other queue until those tasks have run. Fair share needs the
`V9__add_scheduler_task_queue` MySQL migration (see [Storage](/docs/storage/)). Instances still on the previous version keep working against
the migrated table, and their tasks go to the `default` queue.

Fair share is behind the `fair_share_fetch` feature key. The built-in feature gate has it on. If
your service supplies its own `FeatureGate`, fair share is on only once that gate answers true for
`fair_share_fetch`; until then fetches are the random sample and `schedulerQueueWeights` has no
effect. Turning the key off goes back to the random sample.

Against a MySQL table that has not had the migration, this version still schedules and fetches
tasks: it checks for the `queue_name` column once at startup, logs a warning when it is missing,
and then puts every task in the `default` queue and fetches the random sample, whatever the key
says. Apply the migration and restart the instances to get fair share; an instance started before
the migration keeps writing to the `default` queue until it restarts.

| Metric | Meaning |
|---|---|
| `mysqlScheduler.dueQueuesTime` / `sqliteScheduler.dueQueuesTime` | Time taken to list the queues with tasks ready, once per fetch. |

## Operational notes

- **Rolling deploys.** Because a graceful stop removes the member row, a rolling restart hands
  ranges over immediately at each step. Make sure your host calls `SkipperRuntime.stop()` on
  shutdown; a killed process behaves like a crash and its range waits out the liveness window.
- **Uneven work.** Buckets are split evenly, not tasks. Task IDs are UUIDs by default and hash
  uniformly, so shares are even in practice; if you supply your own IDs, keep them varied.
- **Stale members after a crash.** The 60-second liveness threshold governs range reassignment.
  `clusterHeartBeatInterval` controls how quickly survivors refresh their view after that threshold.
  Tasks with active leases become eligible only after the range is reassigned and their leases
  expire.
- **SQLite specifics.** Several processes sharing one SQLite file contend for the database lock.
  Skipper retries transient lock errors on the fetch path, but throughput is bounded by SQLite's
  single-writer model; use MySQL for multi-instance production deployments.
