package com.cirava.backend.automation

import com.cirava.backend.persistence.Tx
import com.cirava.backend.persistence.instant
import com.cirava.backend.persistence.instantOrNull
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/**
 * A rule as the database holds it: identity, the columns the scheduler selects on, and the rule
 * itself as an opaque document (docs/adr/0046).
 *
 * [definition] is deliberately opaque to SQL. The database has no business understanding a rule, and
 * a schema that modelled every condition as a column would have to change for every condition ever
 * added. What *is* denormalised is `trigger_type`, and only because candidate selection must be an
 * index lookup rather than a scan over every rule's JSON.
 */
data class AutomationRow(
    val id: UUID,
    val owner: UUID,
    val subject: UUID,
    val circleId: UUID?,
    val triggerType: String,
    val definition: String,
    val enabled: Boolean,
    val version: Int,
    val cooldownSeconds: Long,
    val nextEvaluationAt: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant
) {
    /**
     * Identifiers, a version and shapes — never the definition. A rule is a sentence about a family's
     * habits, and a log line is where nobody is watching what accumulates (docs/adr/0046).
     */
    override fun toString() =
        "AutomationRow(id=$id, v=$version, enabled=$enabled, trigger=$triggerType, hasCircle=${circleId != null})"
}

/** One thing a rule did, or deliberately did not do. A denial is a record, never a silence. */
data class ExecutionRow(
    val automationId: UUID,
    val version: Int,
    val factId: String,
    val outcome: String,
    val chainId: String,
    val depth: Int,
    val at: Instant
)

object AutomationStore {

    private const val COLUMNS =
        "id, owner, subject, circle_id, trigger_type, definition, enabled, version, cooldown_seconds, next_evaluation_at, created_at, updated_at"

    // ---- rules -----------------------------------------------------------------------------------

    /**
     * Writes a rule, or does nothing if that id already exists.
     *
     * `DO NOTHING` rather than an upsert, and the caller reads the row back: a retried create is the
     * **same** rule answered 200, not a silent overwrite of whatever is there. The same shape V011
     * gave messages, for the same reason — a client that lost a response must be able to retry
     * without wondering what it did.
     */
    fun insert(tx: Tx, row: AutomationRow): Boolean = tx.execute(
        """INSERT INTO automations (id, owner, subject, circle_id, trigger_type, definition, enabled, version, cooldown_seconds, next_evaluation_at, created_at, updated_at)
           VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING""",
        row.id, row.owner, row.subject, row.circleId, row.triggerType, row.definition, row.enabled,
        row.version, row.cooldownSeconds.toInt(), row.nextEvaluationAt, row.createdAt, row.updatedAt
    ) == 1

    /** Records what a rule looked like at a version, so an execution stays readable afterwards. */
    fun insertVersion(tx: Tx, id: UUID, version: Int, definition: String, triggerType: String, at: Instant) {
        tx.execute(
            """INSERT INTO automation_versions (automation_id, version, definition, trigger_type, created_at)
               VALUES (?, ?, ?::jsonb, ?, ?) ON CONFLICT (automation_id, version) DO NOTHING""",
            id, version, definition, triggerType, at
        )
    }

    fun get(tx: Tx, id: UUID, forUpdate: Boolean = false): AutomationRow? =
        tx.queryOne("SELECT $COLUMNS FROM automations WHERE id = ?" + if (forUpdate) " FOR UPDATE" else "", id) { it.toRow() }

    /** One person's rules, newest first. The index is `(owner, created_at DESC)`. */
    fun forOwner(tx: Tx, owner: UUID): List<AutomationRow> =
        tx.query("SELECT $COLUMNS FROM automations WHERE owner = ? ORDER BY created_at DESC", owner) { it.toRow() }

    /** A circle's rules, for a member who wants to know why their phone buzzed. */
    fun forCircle(tx: Tx, circleId: UUID): List<AutomationRow> =
        tx.query("SELECT $COLUMNS FROM automations WHERE circle_id = ? ORDER BY created_at DESC", circleId) { it.toRow() }

    fun countForOwner(tx: Tx, owner: UUID): Int =
        tx.queryOne("SELECT count(*) FROM automations WHERE owner = ?", owner) { it.getInt(1) } ?: 0

    /**
     * The candidates a fact could possibly match: enabled, this trigger type, and either this
     * circle's or this subject's own.
     *
     * This is §49's whole point. Nothing scans the table, nothing loads a definition it will not
     * evaluate, and the two partial indexes are chosen to serve exactly these two predicates.
     */
    fun candidates(tx: Tx, triggerType: String, subject: UUID, circleId: UUID?): List<AutomationRow> =
        if (circleId == null) {
            tx.query(
                "SELECT $COLUMNS FROM automations WHERE enabled AND trigger_type = ? AND subject = ? AND circle_id IS NULL",
                triggerType, subject
            ) { it.toRow() }
        } else {
            tx.query(
                """SELECT $COLUMNS FROM automations WHERE enabled AND trigger_type = ?
                   AND (circle_id = ? OR (circle_id IS NULL AND subject = ?))""",
                triggerType, circleId, subject
            ) { it.toRow() }
        }

    /** Rules whose scheduled moment has come. Partial index, so reactive rules cost the sweep nothing. */
    fun due(tx: Tx, now: Instant, limit: Int): List<AutomationRow> =
        tx.query(
            "SELECT $COLUMNS FROM automations WHERE enabled AND next_evaluation_at IS NOT NULL AND next_evaluation_at <= ? ORDER BY next_evaluation_at LIMIT ?",
            now, limit
        ) { it.toRow() }

    fun update(tx: Tx, row: AutomationRow): Int = tx.execute(
        """UPDATE automations SET trigger_type = ?, definition = ?::jsonb, version = ?, cooldown_seconds = ?,
           next_evaluation_at = ?, updated_at = ? WHERE id = ?""",
        row.triggerType, row.definition, row.version, row.cooldownSeconds.toInt(), row.nextEvaluationAt, row.updatedAt, row.id
    )

    fun setEnabled(tx: Tx, id: UUID, enabled: Boolean, at: Instant): Int =
        tx.execute("UPDATE automations SET enabled = ?, updated_at = ? WHERE id = ?", enabled, at, id)

    fun setNextEvaluation(tx: Tx, id: UUID, at: Instant?): Int =
        tx.execute("UPDATE automations SET next_evaluation_at = ? WHERE id = ?", at, id)

    fun delete(tx: Tx, id: UUID): Int = tx.execute("DELETE FROM automations WHERE id = ?", id)

    /**
     * Disables every rule a departing member owned in a circle, and every rule *about* them.
     *
     * Disabled rather than deleted, and that is the policy decision (§53): a member who comes back
     * should find their rules where they left them, and a rule about somebody who left should stop
     * acting rather than vanish without explanation. Returns the ids, so the caller can say so.
     */
    fun disableForMember(tx: Tx, circleId: UUID, accountId: UUID, at: Instant): List<UUID> {
        val ids = tx.query(
            "SELECT id FROM automations WHERE circle_id = ? AND (owner = ? OR subject = ?) AND enabled FOR UPDATE",
            circleId, accountId, accountId
        ) { it.getObject(1, UUID::class.java) }
        ids.forEach { setEnabled(tx, it, false, at) }
        return ids
    }

    // ---- executions ------------------------------------------------------------------------------

    /**
     * Records an execution, or reports that this exact (rule, version, fact) is already recorded.
     *
     * The primary key is the idempotency guarantee. A retry, a redelivered push or two instances of
     * the maintenance pass cannot produce two actions because the database refuses the second row —
     * and the caller performs the action **only** when this returns true, so the record is made
     * before the side effect rather than after it.
     */
    fun recordExecution(tx: Tx, row: ExecutionRow): Boolean = tx.execute(
        """INSERT INTO automation_executions (automation_id, version, fact_id, outcome, chain_id, depth, at)
           VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT (automation_id, version, fact_id) DO NOTHING""",
        row.automationId, row.version, row.factId, row.outcome, row.chainId, row.depth, row.at
    ) == 1

    fun hasExecuted(tx: Tx, id: UUID, version: Int, factId: String): Boolean =
        tx.queryOne("SELECT 1 FROM automation_executions WHERE automation_id = ? AND version = ? AND fact_id = ?", id, version, factId) { 1 } != null

    fun executions(tx: Tx, id: UUID, limit: Int): List<ExecutionRow> =
        tx.query(
            """SELECT automation_id, version, fact_id, outcome, chain_id, depth, at FROM automation_executions
               WHERE automation_id = ? ORDER BY at DESC LIMIT ?""",
            id, limit
        ) { rs ->
            ExecutionRow(
                automationId = rs.getObject("automation_id", UUID::class.java),
                version = rs.getInt("version"),
                factId = rs.getString("fact_id"),
                outcome = rs.getString("outcome"),
                chainId = rs.getString("chain_id"),
                depth = rs.getInt("depth"),
                at = rs.instant("at")
            )
        }

    fun deleteExecutionsBefore(tx: Tx, cutoff: Instant): Int =
        tx.execute("DELETE FROM automation_executions WHERE at < ?", cutoff)

    // ---- cooldowns -------------------------------------------------------------------------------

    fun lastRunAt(tx: Tx, id: UUID): Instant? =
        tx.queryOne("SELECT last_run_at FROM automation_cooldowns WHERE automation_id = ?", id) { it.instant("last_run_at") }

    fun touchCooldown(tx: Tx, id: UUID, at: Instant) {
        tx.execute(
            "INSERT INTO automation_cooldowns (automation_id, last_run_at) VALUES (?, ?) ON CONFLICT (automation_id) DO UPDATE SET last_run_at = EXCLUDED.last_run_at",
            id, at
        )
    }

    private fun ResultSet.toRow() = AutomationRow(
        id = getObject("id", UUID::class.java),
        owner = getObject("owner", UUID::class.java),
        subject = getObject("subject", UUID::class.java),
        circleId = getObject("circle_id", UUID::class.java),
        triggerType = getString("trigger_type"),
        definition = getString("definition"),
        enabled = getBoolean("enabled"),
        version = getInt("version"),
        cooldownSeconds = getLong("cooldown_seconds"),
        nextEvaluationAt = instantOrNull("next_evaluation_at"),
        createdAt = instant("created_at"),
        updatedAt = instant("updated_at")
    )
}
