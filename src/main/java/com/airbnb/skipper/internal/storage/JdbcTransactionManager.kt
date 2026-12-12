package com.airbnb.skipper.internal.storage

import com.airbnb.skipper.ComponentFactory
import com.airbnb.skipper.SkipperConfig
import com.airbnb.skipper.internal.common.SneakyThrow
import java.sql.Connection
import java.sql.SQLException
import java.sql.SQLIntegrityConstraintViolationException
import java.time.Duration
import java.util.UUID
import java.util.function.Function
import java.util.function.Supplier
import javax.inject.Singleton
import javax.sql.DataSource
import kotlin.random.Random
import org.flywaydb.core.Flyway
import org.sqlite.SQLiteDataSource
import org.sqlite.SQLiteErrorCode
import org.sqlite.SQLiteException

/**
 * Manages connections and transactions over a JDBC [DataSource].
 *
 * This is the backend-agnostic transaction logic shared by the MySQL and SQLite backends: a
 * [DataSource], a [ThreadLocal] holding the current transaction's [Connection], and a nested-aware
 * [execute] that begins/commits/rolls-back/closes only on the outermost transaction.
 *
 * Backend-specific DataSource resolution lives in the nested [MySqlFactory] and [SqliteFactory]
 * [ComponentFactory] implementations, which the MySQL and SQLite stores/schedulers use to obtain a
 * configured manager.
 */
@Singleton
class JdbcTransactionManager(
    private val ds: DataSource,
    /** How long [execute] or [retryOnTransientLockContention] keeps retrying lock contention before it rethrows. */
    private val lockRetryBudget: Duration,
    /** Optional JDBC transaction isolation level applied when starting an outermost transaction. */
    private val transactionIsolation: Int? = null,
) {
    init {
        require(!lockRetryBudget.isNegative && !lockRetryBudget.isZero) { "lockRetryBudget must be positive" }
    }

    private val currentTransaction = ThreadLocal<Connection>()

    /**
     * Get a connection from the pool. This method should be used for non-transactional queries.
     *
     * @return a connection from the pool
     */
    fun getConnection(): Connection = ds.connection

    /**
     * Execute a lambda function within a transaction. If a transaction is already in progress, the
     * existing transaction will be used. If no transaction is in progress, a new transaction will be
     * created and committed after the lambda is executed.
     *
     * In case the lambda throws any exception, the transaction will be rolled back and the exception
     * will be rethrown.
     *
     * Outermost transactions are retried for up to [lockRetryBudget] when they fail with transient
     * lock contention (see [isTransientLockContention]). The SQLite backend serves one logical
     * database from a shared cache across connections, and the engine writes from background
     * scheduler / executor threads concurrently with the calling thread, so a write can lose the
     * race for the table lock and fail with `SQLITE_LOCKED` / `SQLITE_BUSY`. Because a failed attempt
     * is rolled back before the retry, re-running the (DB-only, side-effect-free) lambda on a fresh
     * transaction is safe. Nested calls do not retry — the outermost transaction owns the retry.
     * Backends whose errors never match [isTransientLockContention] (e.g. MySQL) are unaffected.
     *
     * @param lambda the lambda function to execute. The queries inside the lambda must use the
     *     connection passed as an argument to the lambda.
     * @param T the return type of the lambda function
     * @return the result of the lambda function
     */
    fun <T> execute(lambda: Function<Connection, T>): T {
        // Nested calls join the current (outermost) transaction, which owns begin/commit/rollback/close
        // and the contention retry.
        if (inOuterTransaction()) {
            try {
                return lambda.apply(currentTransaction.get())
            } catch (
                @Suppress("TooGenericExceptionCaught") ex: Throwable
            ) {
                throw SneakyThrow.sneakyThrow(ex)
            }
        }
        return retryOnTransientLockContention {
            try {
                begin()
                val result = lambda.apply(currentTransaction.get())
                currentTransaction.get().commit()
                result
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Throwable
            ) {
                rollbackCurrentTransactionQuietly()
                throw SneakyThrow.sneakyThrow(e)
            } finally {
                closeCurrentTransaction()
            }
        }
    }

    /**
     * Runs [lambda] like [execute], but a duplicate-key error becomes [EntityAlreadyExists].
     * That includes a duplicate the database reports only at commit, as TiDB's optimistic transactions do.
     * Inside an outer transaction nothing commits here, so the duplicate surfaces at the outer commit instead.
     * Only MySQL's duplicate-key code (1062) is matched. SQLite reports a duplicate at the statement.
     */
    fun <T> executeInsert(lambda: Function<Connection, T>): T {
        try {
            return execute(lambda)
        } catch (e: SQLIntegrityConstraintViolationException) {
            if (e.errorCode != MYSQL_DUPLICATE_KEY_ERROR) {
                throw e
            }
            throw EntityAlreadyExists()
        }
    }

    /**
     * Runs [action], retrying it when it fails with transient lock contention (see
     * [isTransientLockContention]) for up to [lockRetryBudget], counted from the first failure.
     * Use it for work that gets its own connection from [getConnection] instead of running inside
     * [execute], such as the schedulers' auto-commit fetches and the cluster membership reads.
     * [action] may run more than once, so wrap only work that is safe to repeat, such as a SELECT phase.
     * A write phase should handle contention per statement instead, as the SQLite scheduler's lease loop does.
     */
    fun <T> retryOnTransientLockContention(action: Supplier<T>): T {
        var deadlineNanos: Long? = null
        var backoffMillis = RETRY_BASE_BACKOFF_MILLIS
        while (true) {
            try {
                return action.get()
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Throwable
            ) {
                if (!isTransientLockContention(e)) {
                    throw SneakyThrow.sneakyThrow(e)
                }
                val now = System.nanoTime()
                val deadline = deadlineNanos
                if (deadline == null) {
                    deadlineNanos = now + lockRetryBudget.toNanos()
                } else if (now - deadline >= 0) {
                    throw SneakyThrow.sneakyThrow(e)
                }
            }
            // A growing, randomized back-off so contending writers do not retry in lock-step.
            sleep(backoffMillis + Random.nextLong(RETRY_JITTER_MILLIS + 1))
            backoffMillis = minOf(backoffMillis * 2, RETRY_MAX_BACKOFF_MILLIS)
        }
    }

    private fun sleep(millis: Long) {
        try {
            Thread.sleep(millis)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw SneakyThrow.sneakyThrow(e)
        }
    }

    /**
     * Rolls back the current transaction, swallowing any rollback failure so it cannot mask the
     * original error that triggered the rollback.
     */
    private fun rollbackCurrentTransactionQuietly() {
        try {
            currentTransaction.get()?.rollback()
        } catch (
            @Suppress("TooGenericExceptionCaught") ignored: Throwable
        ) {
            // Best-effort: the original failure is the meaningful one.
        }
    }

    /** Closes the current transaction's connection (best-effort) and clears the thread-local. */
    private fun closeCurrentTransaction() {
        try {
            currentTransaction.get()?.close()
        } catch (
            @Suppress("TooGenericExceptionCaught") ignored: Throwable
        ) {
            // Best-effort close; nothing actionable on failure.
        } finally {
            currentTransaction.remove()
        }
    }

    /**
     * Returns true if [error] (or any cause in its chain) is a transient lock-contention failure
     * worth retrying: SQLite's `SQLITE_BUSY` / `SQLITE_LOCKED` (including extended codes), or
     * MySQL's `ER_LOCK_DEADLOCK` (`1213`) / SQLState `"40001"`.
     */
    fun isTransientLockContention(error: Throwable): Boolean {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is SQLiteException) {
                val primaryCode = cause.resultCode.code and 0xFF
                if (primaryCode == SQLiteErrorCode.SQLITE_BUSY.code || primaryCode == SQLiteErrorCode.SQLITE_LOCKED.code) {
                    return true
                }
            } else if (cause is SQLException) {
                if (cause.errorCode == MYSQL_DEADLOCK_ERROR || cause.sqlState == SQLSTATE_SERIALIZATION_FAILURE) {
                    return true
                }
            }
            cause = cause.cause
        }
        return false
    }

    private fun begin() {
        try {
            if (!inOuterTransaction()) {
                val conn = getConnection()
                if (transactionIsolation != null && conn.transactionIsolation != transactionIsolation) {
                    conn.transactionIsolation = transactionIsolation
                }
                currentTransaction.set(conn)
                conn.autoCommit = false
            }
        } catch (
            @Suppress("TooGenericExceptionCaught") ex: Throwable
        ) {
            throw SneakyThrow.sneakyThrow(ex)
        }
    }

    private fun inOuterTransaction(): Boolean = currentTransaction.get() != null

    companion object {
        /** Back-off before the first retry; it doubles on each further retry. */
        private const val RETRY_BASE_BACKOFF_MILLIS = 5L

        /** Longest back-off between retries, before jitter. */
        private const val RETRY_MAX_BACKOFF_MILLIS = 100L

        /** Upper bound (inclusive) of the random jitter added to each retry back-off. */
        private const val RETRY_JITTER_MILLIS = 15L

        /** MySQL's error code for a duplicate entry on a primary or unique key; TiDB uses the same code. */
        private const val MYSQL_DUPLICATE_KEY_ERROR = 1062

        /** MySQL's error code for InnoDB deadlock (`ER_LOCK_DEADLOCK`). */
        private const val MYSQL_DEADLOCK_ERROR = 1213

        /** Standard SQLState for serialization/deadlock rollback (`40001`). */
        private const val SQLSTATE_SERIALIZATION_FAILURE = "40001"
    }

    /**
     * Builds a [JdbcTransactionManager] over the MySQL [DataSource] supplied on the
     * [SkipperConfig.mySqlDataSource] field. Used by the MySQL-backed store and scheduler.
     */
    class MySqlFactory : ComponentFactory<JdbcTransactionManager> {
        override fun create(config: SkipperConfig): JdbcTransactionManager {
            val dataSource =
                config.mySqlDataSource
                    ?: throw IllegalStateException("mySqlDataSource must be set on SkipperConfig")
            return JdbcTransactionManager(
                dataSource,
                config.lockContentionRetryBudget,
                config.mySqlTransactionIsolation,
            )
        }
    }

    /**
     * Builds a [JdbcTransactionManager] over the SQLite [DataSource] resolved from
     * [SkipperConfig.sqliteDataSource], ensuring the schema exists first.
     *
     * If [SkipperConfig.sqliteDataSource] is set, that caller-supplied DataSource is used directly
     * (a durable on-disk database is configured by passing a `SQLiteDataSource` with a
     * `jdbc:sqlite:<path>` URL). When it is `null`, the default shared in-memory DataSource is built
     * (see [buildSharedInMemoryDataSource]).
     *
     * In every case the schema is bootstrapped via Flyway (the `db/sqlite/V*.sql` SQLite-dialect
     * migrations) before the manager is returned, so the five Skipper tables exist before any store or
     * scheduler touches the database. This mirrors how the MySQL backend uses Flyway, and lets the
     * in-memory default self-bootstrap with zero external infrastructure.
     */
    class SqliteFactory
        @JvmOverloads
        constructor(
            /** Overrides [SkipperConfig.sqliteDataSource] when set; see [fileDataSource]. */
            private val dataSourceOverride: DataSource? = null,
        ) : ComponentFactory<JdbcTransactionManager> {
            override fun create(config: SkipperConfig): JdbcTransactionManager {
                val dataSource = dataSourceOverride ?: config.sqliteDataSource ?: buildSharedInMemoryDataSource()
                migrateSqliteSchema(dataSource, config.tablePrefix)
                return JdbcTransactionManager(dataSource, config.lockContentionRetryBudget)
            }

            /**
             * Builds the default shared in-memory SQLite DataSource.
             *
             * A plain `jdbc:sqlite::memory:` URL gives every connection its own private database, which
             * breaks Skipper's multi-store-over-one-database model. We instead use a uniquely-named
             * shared-cache in-memory URL (`jdbc:sqlite:file:<uuid>?mode=memory&cache=shared`) so that all
             * connections from this DataSource see the same database. The UUID makes each built default
             * DataSource distinct, so independent (e.g. parallel) consumers do not collide on one shared
             * in-memory database.
             *
             * A shared-cache in-memory SQLite database is destroyed when its last connection closes. To
             * keep it alive for the DataSource's lifetime, we open one keep-alive connection and never
             * close it — it is intentionally leaked for the life of the process / DataSource. The pooled
             * connections handed out by `getConnection()` may open and close freely without losing the
             * database's contents.
             */
            private fun buildSharedInMemoryDataSource(): DataSource {
                val url = "jdbc:sqlite:file:" + UUID.randomUUID() + "?mode=memory&cache=shared"
                val dataSource = SQLiteDataSource()
                dataSource.url = url
                try {
                    // Held open for the DataSource's lifetime so the shared in-memory database is not destroyed
                    // when individual pooled connections close. Intentionally never closed.
                    @Suppress("UNUSED_VARIABLE")
                    val keepAlive = dataSource.connection
                } catch (e: java.sql.SQLException) {
                    throw SneakyThrow.sneakyThrow(e)
                }
                return dataSource
            }

            companion object {
                /** A [DataSource] for a durable on-disk SQLite database at [path] (`jdbc:sqlite:<path>`). */
                @JvmStatic
                fun fileDataSource(path: String): DataSource {
                    val dataSource = SQLiteDataSource()
                    dataSource.url = "jdbc:sqlite:$path"
                    return dataSource
                }

                /**
                 * Bootstraps the SQLite schema on [dataSource] via Flyway, pointed at the SQLite-dialect
                 * migrations (`classpath:db/sqlite`). Flyway tracks applied migrations, so this is idempotent
                 * and safe to call on every factory build.
                 *
                 * The migration DDL is templated with the `${tablePrefix}` Flyway placeholder, so
                 * [tablePrefix] must be supplied here: Flyway's `placeholderReplacement` defaults to `true`,
                 * and resolving the migration (even on an up-to-date, no-op run) fails with "No value
                 * provided for placeholder: tablePrefix" if it is missing.
                 */
                private fun migrateSqliteSchema(
                    dataSource: DataSource,
                    tablePrefix: String
                ) {
                    val flyway = Flyway()
                    flyway.setDataSource(dataSource)
                    flyway.setLocations("classpath:db/sqlite")
                    flyway.setPlaceholders(mapOf("tablePrefix" to tablePrefix))
                    flyway.migrate()
                }
            }
        }
}
