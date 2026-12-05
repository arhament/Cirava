package com.cirava.backend.persistence

import com.cirava.backend.testing.TestInfra
import kotlinx.coroutines.test.runTest
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.exception.FlywayValidateException
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.nio.file.Paths
import java.sql.SQLException
import kotlin.math.abs

/**
 * The schema as the product will find it: versioned, checksummed, PostGIS-enabled and
 * reachable only through the least-privileged application role.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MigrationsTest {
    private val db = TestInfra.openDb()

    @AfterAll
    fun close() = db.close()

    @Test
    fun `a clean database migrates and a second run is a no-op`() {
        // TestInfra ran the first migration; the second must find nothing to do and validate what is there.
        val again = Db.migrate(TestInfra.databaseConfig)
        assertEquals(0, again.migrationsExecuted)
    }

    @Test
    fun `the schema history records the baseline as applied successfully`() = runTest {
        val rows = db.read { tx ->
            tx.query("SELECT version, description, success, checksum FROM flyway_schema_history ORDER BY installed_rank") { rs ->
                Triple(rs.getString("version"), rs.getString("description"), rs.getBoolean("success") to rs.getObject("checksum"))
            }
        }
        assertEquals(listOf("001", "002", "003", "004", "005", "006", "007", "008", "009", "010", "011", "012", "013", "014", "015", "016", "017", "018", "019", "020", "021", "022", "023", "024", "025", "026", "027", "028", "029", "030", "031", "032", "033", "034"), rows.map { it.first })
        assertEquals("baseline", rows.first().second)
        assertTrue(rows.all { it.third.first })
        assertTrue(rows.all { it.third.second != null }, "checksums recorded")
    }

    @Test
    fun `a tampered checksum is refused before any migration runs`() {
        TestInfra.migratorConnection().use { c ->
            c.createStatement().use { it.executeUpdate("UPDATE flyway_schema_history SET checksum = checksum + 1 WHERE version = '001'") }
            try {
                assertThrows<FlywayValidateException> { Db.migrate(TestInfra.databaseConfig) }
            } finally {
                c.createStatement().use { it.executeUpdate("UPDATE flyway_schema_history SET checksum = checksum - 1 WHERE version = '001'") }
            }
        }
        assertEquals(0, Db.migrate(TestInfra.databaseConfig).migrationsExecuted)
    }

    @Test
    fun `the previous backend still starts on a database that has the refresh migrations`() = runTest {
        // A rollback of the code after V033/V034 ran (audit I1): the old build knows migrations up to 032 only. Flyway,
        // configured exactly as Db.migrate configures it, must accept the newer applied versions instead of refusing to start.
        val source = Paths.get(javaClass.classLoader.getResource("db/migration")!!.toURI())
        val previous = Files.createTempDirectory("cirava-previous-migrations")
        try {
            Files.list(source).use { files ->
                files.filter { val v = it.fileName.toString().substringAfter('V').substringBefore("__"); v.toInt() <= 32 }
                    .forEach { Files.copy(it, previous.resolve(it.fileName)) }
            }
            assertEquals(32, Files.list(previous).use { it.count() }.toInt())
            val config = TestInfra.databaseConfig
            val flyway = Flyway.configure()
                .dataSource(config.jdbcUrl, config.migrationUsername, config.migrationPassword)
                .locations("filesystem:$previous")
                .validateOnMigrate(true).validateMigrationNaming(true).baselineOnMigrate(false).cleanDisabled(true)
                .load()
            flyway.validate()
            assertEquals(0, flyway.migrate().migrationsExecuted)
        } finally {
            Files.list(previous).use { files -> files.forEach { Files.delete(it) } }
            Files.delete(previous)
        }
        // Everything the new migrations added is optional to the old code: nullable, or with a default.
        val required = db.read { tx ->
            tx.query(
                """SELECT column_name FROM information_schema.columns WHERE table_name = 'sessions'
                   AND column_name IN ('refresh_confirmed_at', 'previous_refresh_expires_at', 'refresh_replays', 'device_public_key')
                   AND is_nullable = 'NO' AND column_default IS NULL"""
            ) { it.getString(1) }
        }
        assertEquals(emptyList<String>(), required)
    }

    @Test
    fun `PostGIS is installed and computes geodesic distance`() = runTest {
        val version = db.read { tx -> tx.queryOne("SELECT PostGIS_Version()") { rs -> rs.getString(1) } }
        assertNotNull(version)
        assertTrue(version!!.startsWith("3."), "PostGIS 3.x, got $version")
        // One degree of latitude along the prime meridian, on the WGS84 spheroid: about 110.57 km.
        val metres = db.read { tx ->
            tx.queryOne("SELECT ST_Distance(ST_SetSRID(ST_MakePoint(0, 0), 4326)::geography, ST_SetSRID(ST_MakePoint(0, 1), 4326)::geography)") { rs -> rs.getDouble(1) }
        }!!
        assertTrue(abs(metres - 110_574.0) < 50.0, "expected ~110574 m, got $metres")
    }

    @Test
    fun `the application role can change rows but never the schema`() = runTest {
        // DML through the pool (cirava_app) works…
        val inserted = db.transaction { tx ->
            tx.execute(
                "INSERT INTO idempotency_keys (scope, idem_key, request_hash, created_at, expires_at) VALUES (?, ?, ?, now(), now())",
                "privilege-test", "privilege-key-1", "0".repeat(64)
            )
        }
        assertEquals(1, inserted)
        db.transaction { tx -> tx.execute("DELETE FROM idempotency_keys WHERE scope = ?", "privilege-test") }
        // …and DDL is refused with insufficient_privilege, so a compromised process cannot rewrite the schema.
        val ddl = assertThrows<SQLException> { db.transaction { tx -> tx.execute("CREATE TABLE privilege_probe (id int)") } }
        assertEquals("42501", ddl.sqlState)
        val truncate = assertThrows<SQLException> { db.transaction { tx -> tx.execute("TRUNCATE outbox_events") } }
        assertEquals("42501", truncate.sqlState)
        // The migration ledger and the spatial reference catalogue are readable, never writable, by the application.
        assertEquals(34, db.read { tx -> tx.query("SELECT version FROM flyway_schema_history") { rs -> rs.getString(1) } }.size)
        val ledger = assertThrows<SQLException> { db.transaction { tx -> tx.execute("DELETE FROM flyway_schema_history") } }
        assertEquals("42501", ledger.sqlState)
        val srs = assertThrows<SQLException> { db.transaction { tx -> tx.execute("DELETE FROM spatial_ref_sys WHERE srid = 4326") } }
        assertEquals("42501", srs.sqlState)
    }

    @Test
    fun `the pool identifies itself and answers health checks`() = runTest {
        assertTrue(db.isHealthy())
        val appName = db.read { tx -> tx.queryOne("SELECT current_setting('application_name'), current_user") { rs -> rs.getString(1) to rs.getString(2) } }
        assertEquals("cirava-backend" to TestInfra.APP_ROLE, appName)
    }

    @Test
    fun `table constraints hold the documented bounds`() = runTest {
        // outbox status is closed; idempotency keys have the API's length rule; hashes are sha-256 hex.
        val badStatus = assertThrows<SQLException> {
            db.transaction { tx ->
                tx.execute("INSERT INTO outbox_events (id, aggregate_type, aggregate_id, event_type, payload, created_at, available_at, status) VALUES (gen_random_uuid(), 'a', 'b', 'c', '{}', now(), now(), 'bogus')")
            }
        }
        assertEquals("23514", badStatus.sqlState)
        val shortKey = assertThrows<SQLException> {
            db.transaction { tx -> tx.execute("INSERT INTO idempotency_keys (scope, idem_key, request_hash, created_at, expires_at) VALUES ('s', 'short', ?, now(), now())", "0".repeat(64)) }
        }
        assertEquals("23514", shortKey.sqlState)
        val indexes = db.read { tx -> tx.query("SELECT indexname FROM pg_indexes WHERE tablename IN ('outbox_events', 'idempotency_keys')") { rs -> rs.getString(1) } }
        assertTrue("outbox_events_pending_idx" in indexes && "idempotency_keys_expires_idx" in indexes, "indexes present: $indexes")
    }
}
