package com.airbnb.skipper.internal.storage

import com.airbnb.skipper.SkipperConfig
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Function
import javax.sql.DataSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class JdbcTransactionManagerMySqlTest {
    @Test
    fun mySqlFactoryAppliesReadCommittedIsolationByDefault() {
        val ds = mock<DataSource>()
        val conn = mock<Connection>()
        whenever(ds.connection).thenReturn(conn)
        whenever(conn.transactionIsolation).thenReturn(Connection.TRANSACTION_REPEATABLE_READ)

        val config = SkipperConfig.forService("test").apply { mySqlDataSource = ds }
        val manager = JdbcTransactionManager.MySqlFactory().create(config)

        val result = manager.execute(Function { "ok" })
        assertEquals("ok", result)
        verify(conn).transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
        verify(conn).autoCommit = false
        verify(conn).commit()
    }

    @Test
    fun retriesMySqlDeadlockError1213AndSqlState40001() {
        val ds = mock<DataSource>()
        val conn = mock<Connection>()
        whenever(ds.connection).thenReturn(conn)
        whenever(conn.transactionIsolation).thenReturn(Connection.TRANSACTION_READ_COMMITTED)

        val manager = JdbcTransactionManager(ds, Duration.ofSeconds(2), Connection.TRANSACTION_READ_COMMITTED)
        val attempts = AtomicInteger(0)

        val result =
            manager.execute(
                Function {
                    if (attempts.incrementAndGet() < 3) {
                        throw SQLException("Deadlock found when trying to get lock", "40001", 1213)
                    }
                    "recovered"
                },
            )

        assertEquals("recovered", result)
        assertEquals(3, attempts.get())
    }

    @Test
    fun doesNotRetryNonLockContentionSqlErrors() {
        val ds = mock<DataSource>()
        val conn = mock<Connection>()
        whenever(ds.connection).thenReturn(conn)
        whenever(conn.transactionIsolation).thenReturn(Connection.TRANSACTION_READ_COMMITTED)

        val manager = JdbcTransactionManager(ds, Duration.ofSeconds(2), Connection.TRANSACTION_READ_COMMITTED)
        assertTrue(manager.isTransientLockContention(SQLException("Deadlock", "40001", 1213)))
        assertFalse(manager.isTransientLockContention(SQLException("Syntax error", "42000", 1064)))

        assertThrows(SQLException::class.java) {
            manager.execute(Function<Connection, String> { throw SQLException("Syntax error", "42000", 1064) })
        }
    }
}
