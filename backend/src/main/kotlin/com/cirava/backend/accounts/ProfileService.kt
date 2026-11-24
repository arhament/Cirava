package com.cirava.backend.accounts

import com.cirava.backend.persistence.Db
import com.cirava.contract.v1.DisplayNames
import java.time.Clock
import java.util.UUID

/**
 * Display names (docs/adr/0053). A person may name themselves; the name is visible to themselves and
 * to people who are, right now, active members of an active circle with them — the same people who
 * could already see them in that circle. Two more people need to know who somebody is (2026-11-24):
 * the owner or an admin asked to confirm them, and a person they asked to be their emergency contact,
 * until that person declines. A stranger, a former circle-mate, or someone only invited sees nothing.
 * The email address is never a name and is never returned here.
 */
class ProfileService(private val db: Db, private val clock: Clock) {

    sealed interface Outcome {
        data class Ok(val displayName: String?) : Outcome
        data class Invalid(val message: String) : Outcome
    }

    suspend fun own(actor: UUID): String? = db.read { tx ->
        tx.queryOne("SELECT display_name FROM accounts WHERE id = ?", actor) { it.getString("display_name") }
    }

    suspend fun set(actor: UUID, raw: String?): Outcome {
        val name = try { DisplayNames.normalize(raw) } catch (e: IllegalArgumentException) { return Outcome.Invalid(e.message ?: "That name can't be used.") }
        db.transaction { tx -> tx.execute("UPDATE accounts SET display_name = ?, updated_at = ? WHERE id = ?", name, clock.instant(), actor) }
        return Outcome.Ok(name)
    }

    /** The names [actor] may see now: their own, and those of the people described above who chose one. */
    suspend fun visibleNames(actor: UUID): Map<UUID, String> = db.read { tx ->
        tx.query(
            """
            SELECT DISTINCT a.id, a.display_name FROM accounts a
            WHERE a.display_name IS NOT NULL AND a.state = 'active' AND (
                a.id = ?
                OR EXISTS (
                    SELECT 1 FROM memberships mine
                    JOIN memberships theirs ON theirs.circle_id = mine.circle_id AND theirs.account_id = a.id AND theirs.state = 'Active'
                    JOIN circles c ON c.id = mine.circle_id AND c.lifecycle = 'active'
                    WHERE mine.account_id = ? AND mine.state = 'Active'
                )
                OR EXISTS (
                    SELECT 1 FROM memberships mine
                    JOIN memberships asking ON asking.circle_id = mine.circle_id AND asking.account_id = a.id AND asking.state = 'Pending'
                    JOIN circles c ON c.id = mine.circle_id AND c.lifecycle = 'active'
                    WHERE mine.account_id = ? AND mine.state = 'Active' AND mine.role IN ('Owner', 'Admin')
                )
                OR EXISTS (
                    SELECT 1 FROM emergency_contacts e
                    WHERE e.owner_id = a.id AND e.account_id = ? AND e.verification IN ('Pending', 'Verified')
                )
            )
            """.trimIndent(),
            actor, actor, actor, actor
        ) { it.getObject("id", UUID::class.java) to it.getString("display_name") }.toMap()
    }
}
