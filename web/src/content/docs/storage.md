---
title: Storage Backends
description: Where Skipper persists workflow state — an embedded SQLite store by default, MySQL for production, behind pluggable interfaces.
section: Guides
order: 17
---

Skipper persists workflow state and schedules work through two pluggable interfaces: a
**workflow store** and a **scheduler**. Both are set on your `SkipperConfig`, so you can run
Skipper on the embedded default to start, then point it at your production database — without
changing any workflow code.

## The default: embedded SQLite

Out of the box, Skipper uses an **embedded SQLite** store. With no configuration it runs
fully **in-memory**, so you can build and run workflows with zero setup:

```kotlin
val config = SkipperConfig.forService("my-service") // in-memory SQLite, nothing else needed
```

```java
SkipperConfig config = SkipperConfig.forService("my-service"); // in-memory SQLite, nothing else needed
```

The in-memory store keeps no data after the process exits, which is exactly what you want for
getting started, local development, and tests. For a durable single-node store, back SQLite
with a file instead. Give both factories the same path so the store and the scheduler share one
database:

```kotlin
import com.airbnb.skipper.internal.scheduler.sqlite.SqliteScheduler
import com.airbnb.skipper.internal.storage.sqlite.SqliteWorkflowStore

val config = SkipperConfig.forService("my-service").apply {
  workflowStore = SqliteWorkflowStore.Factory("skipper.db")
  scheduler = SqliteScheduler.Factory("skipper.db")
}
```

```java
import com.airbnb.skipper.internal.scheduler.sqlite.SqliteScheduler;
import com.airbnb.skipper.internal.storage.sqlite.SqliteWorkflowStore;

SkipperConfig config = SkipperConfig.forService("my-service");
config.setWorkflowStore(new SqliteWorkflowStore.Factory("skipper.db"));
config.setScheduler(new SqliteScheduler.Factory("skipper.db"));
```

If you already manage a `javax.sql.DataSource` (for pooling, or to point at a path decided at
runtime), set `sqliteDataSource` on the config instead and keep the no-argument factories:

```kotlin
config.sqliteDataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:skipper.db" }
```

```java
SQLiteDataSource ds = new SQLiteDataSource();
ds.setUrl("jdbc:sqlite:skipper.db");
config.setSqliteDataSource(ds);
```

The SQLite backend creates and migrates its own schema on startup (from `db/sqlite` in the jar),
so there is no manual migration step in either mode.

SQLite is single-node by design. To run multiple Skipper instances against shared state — the
typical production setup — use MySQL.

## MySQL (production)

The MySQL adapter stores Skipper's tables in the same database your application already uses,
so Skipper adds **no new critical dependency** and supports running multiple instances against
shared state. Set the factories and provide a JDBC `DataSource`:

```kotlin
val config = SkipperConfig.forService("my-service").apply {
  workflowStore = MySqlWorkflowStore.Factory()
  scheduler = MySqlScheduler.Factory()
  mySqlDataSource = dataSource
}
```

```java
SkipperConfig config = SkipperConfig.forService("my-service");
config.setWorkflowStore(new MySqlWorkflowStore.Factory());
config.setScheduler(new MySqlScheduler.Factory());
config.setMySqlDataSource(dataSource);
```

### Creating the schema

The MySQL adapter requires its schema to exist. Skipper's schema ships as versioned **Flyway
migrations** bundled in the jar under `db/migration` (they create Skipper's tables under a
configurable prefix — `skipper_*` by default, or `tempo_*` for deployments that keep the legacy
names, set via `SkipperConfig.tablePrefix`).
Apply them to your database **once, before the first run** — Skipper does not run them
automatically. The simplest way is to point Flyway at the bundled migrations on the classpath:

```kotlin
Flyway.configure()
  .dataSource(dataSource)
  .locations("classpath:db/migration") // migrations bundled in the Skipper jar
  .load()
  .migrate()
```

If you manage schema changes with your own tooling, apply the `V*__*.sql` files from
`db/migration` in order instead.

If your tooling is declarative (you give it each table's desired `CREATE TABLE` and it works out
the changes), use `db/schema/mysql` instead. It holds each table's `CREATE TABLE` as it stands
after all the migrations, with the table prefix written as `${tablePrefix}`, as in the migration
files. It leaves out `schema_migrations`, which only records which migrations ran. When you
upgrade Skipper, read the release's new migrations before you give your tool the new files. Your
tool can work out added columns and indexes, but not a rename or a change to existing data.

### Character set

Skipper's tables use `utf8mb4` with the `utf8mb4_bin` collation. Text may hold any Unicode
character, and ids that differ only in case are different ids. This needs MySQL 5.7.9 or later (or
MariaDB 10.2 or later) with the default `DYNAMIC` row format. Your connection's character set must
also be `utf8mb4`, set on your JDBC URL or connection pool.

Tables created before migration `V8` used 3-byte `utf8`. `V8` converts every text column and
shortens `workflow_method` to 191 characters. Before you run it, check that
`SELECT MAX(CHAR_LENGTH(workflow_method))` on your `workflow_instances` table returns 191 or less.
Run it in strict SQL mode, so a longer method name stops the migration instead of being cut. Each
statement copies its whole table and blocks writes while it runs, so apply it in a quiet window or
with an online schema-change tool. If your own tool applies the schema, it must convert each
existing column, not only the table default. Afterwards, `information_schema.COLUMNS` should show
`utf8mb4_bin` for every text column of Skipper's tables.

If your service runs Flyway when it starts, as Spring Boot does and as the Dropwizard example does,
the first instance of the new version runs `V8` as it boots. In a rolling deploy, older instances
are still writing at that moment, and `V8` blocks their writes while it copies each table. Run `V8`
yourself before you deploy the new version, at a time you choose.

After `V8`, a lookup must use the same case as the stored id: `Order-1` no longer finds `order-1`.

If you roll back to the older version, leave the tables as they are: older instances keep working on
the converted tables. Undoing `V8` is not safe. Once the tables hold ids that differ only in case,
converting them back to `utf8` fails on duplicate keys. Once they hold any 4-byte character,
converting them back fails in strict SQL mode and loses those characters otherwise.

### Value size

Skipper stores each serialized value (a workflow's input, state and result, an action's
checkpoint, a signal's input, a task's payload) in a `mediumtext` column. The column holds up to
16 MB, but server settings usually stop a write sooner:

- MySQL rejects a statement larger than `max_allowed_packet`, which is 4 MB by default on MySQL 5.7
  and 64 MB on 8.0.
- TiDB limits a whole row to 6 MB by default (the `txn-entry-size-limit` setting), so all of a
  row's values must fit in 6 MB together.

Before migration `V10`, these columns were `text`, which holds 64 KB. `V10` widens them. On MySQL
and MariaDB, each statement copies its whole table and blocks writes while it runs, as `V8` does.
Run it yourself at a time you choose, in a quiet window or with an online schema-change tool.
Older versions keep working on the widened tables, so a rollback needs no schema change.

### Running multiple instances

Several instances of your service can share one MySQL database. Leases keep any task from being
processed twice, but by default every instance polls the whole scheduler queue and they compete
for the same rows. Enable **task partitioning** so each instance fetches only its own share:

```kotlin
val config = SkipperConfig.forService("my-service").apply {
  workflowStore = MySqlWorkflowStore.Factory()
  scheduler = MySqlScheduler.Factory()
  clusterMembershipManager = JdbcClusterMembershipManager.MySqlFactory()
  mySqlDataSource = dataSource
  clusterMemberName = System.getenv("HOSTNAME") // unique per instance; defaults to the hostname
}
```

How membership, bucket ranges, and failover work, and how to watch it in the admin UI, is covered
in **[Scaling Out & Task Partitioning](/docs/scaling-out/)**.

## Serialization

Workflow state, action results, signals, and errors are persisted as serialized blobs.
Types must be serializable — a primitive, or a POJO/data class that Jackson can serialize
(no top-level generics). Before persisting an argument, Skipper checks it by serializing it,
reading it back, and comparing the two with `equals()`, so **the type must implement `equals()`
and `hashCode()` over its serialized fields**. Kotlin data classes do this automatically; a
Java class needs them written out (or Lombok's `@Value`/`@Data`). Java records work when your
service runs on Jackson 2.12 or later: Skipper compiles against Jackson 2.9, which predates
records, but runs on whichever Jackson 2.x your build resolves. Declare the version yourself
rather than relying on what another dependency brings; the
[`insurance-claim-agents`](https://github.com/airbnb/skipper/tree/main/examples/insurance-claim-agents)
example does this with the Jackson BOM. Serialization is kept
backwards compatible so that data written by an older version can still be read after an
upgrade. See **[Troubleshooting](/docs/troubleshooting/)** if you hit a serialization error.
