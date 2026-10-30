package com.cirava.backend.api

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.sql.SQLTransientConnectionException

/** A database outage is a 503 with Retry-After; a database *bug* stays a 500 (Phase 22 failure drill). */
class DatabaseUnavailableTest {
    @Test
    fun `no connection from the pool, or a lost connection, is an outage, however deeply wrapped`() {
        assertTrue(SQLTransientConnectionException("pool timeout").isDatabaseUnavailable())
        assertTrue(IllegalStateException("wrapped", SQLException("connection refused", "08001")).isDatabaseUnavailable())
        assertTrue(RuntimeException(RuntimeException(SQLException("terminated", "08006"))).isDatabaseUnavailable())
    }

    @Test
    fun `a constraint violation or any other failure is not`() {
        assertFalse(SQLException("duplicate key", "23505").isDatabaseUnavailable())
        assertFalse(IllegalArgumentException("bad").isDatabaseUnavailable())
        assertFalse(SQLException("no state").isDatabaseUnavailable())
    }
}
