package com.cirava.backend.persistence

import com.cirava.backend.infrastructure.BackendConfig
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.output.MigrateResult
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import javax.sql.DataSource

/**
 * PostgreSQL through plain, parameterised JDBC behind a small transactional API
 * (docs/adr/0032). No ORM: every statement is explicit SQL that a reviewer can read
 * and `EXPLAIN`, every write happens inside [Db.transaction], and the transactional
 * outbox rides the same connection as the state it describes.
 *
 * The pool is the application's least-privileged role; migrations may use a separate,
 * more privileged role ([BackendConfig.Database.migrationUsername]).
 */
class Db(private val dataSource: DataSource) : AutoCloseable {

    /**
     * Runs [block] in one database transaction on the IO dispatcher. Commits on normal
     * return, rolls back on any throwable, and never leaks a connection.
     */
    suspend fun <T> transaction(block: (Tx) -> T): T = withContext(Dispatchers.IO) {
        val hooks = ArrayList<suspend () -> Unit>()
        val out = dataSource.connection.use { c ->
            val previous = c.autoCommit
            c.autoCommit = false
            try {
                val tx = Tx(c, hooks)
                val out = block(tx)
                c.commit()
                out
            } catch (t: Throwable) {
                runCatching { c.rollback() }
                throw t
            } finally {
                runCatching { c.autoCommit = previous }
            }
        }
        // After-commit hooks run once the connection is back in the pool, so a hook that opens
        // its own transaction (the outbox nudge, docs/adr/0036) can never starve the pool.
        hooks.forEach { it() }
        out
    }

    /** A single auto-committed read on the IO dispatcher. */
    suspend fun <T> read(block: (Tx) -> T): T = withContext(Dispatchers.IO) {
        dataSource.connection.use { c -> block(Tx(c)) }
    }

    /** True when the database answers a trivial query within the driver's timeout. */
    suspend fun isHealthy(): Boolean = runCatching {
        read { tx -> tx.queryOne("SELECT 1") { rs -> rs.getInt(1) } == 1 }
    }.getOrDefault(false)

    override fun close() = (dataSource as? AutoCloseable)?.close() ?: Unit

    companion object {
        private val log = LoggerFactory.getLogger(Db::class.java)

        fun open(config: BackendConfig.Database): Db = Db(pool(config.jdbcUrl, config.username, config.password, config.poolSize))

        private fun pool(url: String, user: String, password: String, size: Int): HikariDataSource = HikariDataSource(HikariConfig().apply {
            jdbcUrl = url
            username = user
            this.password = password
            maximumPoolSize = size
            minimumIdle = 1
            connectionTimeout = 5_000
            validationTimeout = 2_000
            poolName = "cirava-db"
            // Every statement carries the pool's identity; a query plan review can find it.
            addDataSourceProperty("ApplicationName", "cirava-backend")
            // Defence in depth: the application never needs to change a schema at runtime.
            addDataSourceProperty("reWriteBatchedInserts", "true")
        })

        /**
         * Applies the versioned migrations under `db/migration` with checksum validation.
         * Uses the migration role when one is configured. Safe to call on an empty
         * database and on an up-to-date one (no-op).
         */
        fun migrate(config: BackendConfig.Database): MigrateResult {
            val flyway = Flyway.configure()
                .dataSource(config.jdbcUrl, config.migrationUsername, config.migrationPassword)
                .locations("classpath:db/migration")
                .validateOnMigrate(true)
                .validateMigrationNaming(true)
                .baselineOnMigrate(false)
                .cleanDisabled(true)
                .load()
            val result = flyway.migrate()
            log.info("db.migrated migrations={} target={}", result.migrationsExecuted, result.targetSchemaVersion)
            return result
        }
    }
}

/** One connection inside one transaction (or one auto-committed read). Parameter binding only. */
class Tx(val connection: Connection, private val afterCommitHooks: MutableList<suspend () -> Unit>? = null) {

    /**
     * Runs [hook] after this transaction commits, outside the connection. Never runs on a
     * rollback. Only a [Db.transaction] supports it; a read has nothing to commit.
     */
    fun afterCommit(hook: suspend () -> Unit) {
        val hooks = afterCommitHooks ?: throw IllegalStateException("afterCommit needs a transaction, not a read")
        hooks += hook
    }

    fun <T> query(sql: String, vararg params: Any?, map: (ResultSet) -> T): List<T> =
        connection.prepareStatement(sql).use { st ->
            bind(st, params)
            st.executeQuery().use { rs ->
                val out = ArrayList<T>()
                while (rs.next()) out += map(rs)
                out
            }
        }

    fun <T> queryOne(sql: String, vararg params: Any?, map: (ResultSet) -> T): T? =
        connection.prepareStatement(sql).use { st ->
            bind(st, params)
            st.executeQuery().use { rs -> if (rs.next()) map(rs) else null }
        }

    fun execute(sql: String, vararg params: Any?): Int =
        connection.prepareStatement(sql).use { st -> bind(st, params); st.executeUpdate() }

    private fun bind(st: PreparedStatement, params: Array<out Any?>) {
        params.forEachIndexed { i, p ->
            when (p) {
                null -> st.setObject(i + 1, null)
                is java.time.Instant -> st.setObject(i + 1, java.time.OffsetDateTime.ofInstant(p, java.time.ZoneOffset.UTC))
                is java.util.UUID -> st.setObject(i + 1, p)
                is Enum<*> -> st.setString(i + 1, p.name)
                else -> st.setObject(i + 1, p)
            }
        }
    }
}

/** Reads a `timestamptz` column as an [java.time.Instant]; the database is the clock of record, in UTC. */
fun ResultSet.instant(column: String): java.time.Instant = getObject(column, java.time.OffsetDateTime::class.java).toInstant()
fun ResultSet.instantOrNull(column: String): java.time.Instant? = getObject(column, java.time.OffsetDateTime::class.java)?.toInstant()
