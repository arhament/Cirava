package com.cirava.backend.planner

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.Coordinate
import com.cirava.app.domain.planner.Announcement
import com.cirava.app.domain.planner.AnnouncementId
import com.cirava.app.domain.planner.Assignment
import com.cirava.app.domain.planner.Attendee
import com.cirava.app.domain.planner.Birthday
import com.cirava.app.domain.planner.BirthdayId
import com.cirava.app.domain.planner.BirthdaySubject
import com.cirava.app.domain.planner.Gathering
import com.cirava.app.domain.planner.GatheringGrantId
import com.cirava.app.domain.planner.GatheringGrantState
import com.cirava.app.domain.planner.GatheringId
import com.cirava.app.domain.planner.GatheringLifecycle
import com.cirava.app.domain.planner.GatheringShareGrant
import com.cirava.app.domain.planner.GatheringVisibility
import com.cirava.app.domain.planner.Recurrence
import com.cirava.app.domain.planner.RecurrenceException
import com.cirava.app.domain.planner.RecurrenceFrequency
import com.cirava.app.domain.planner.Rsvp
import com.cirava.app.domain.planner.ShoppingItem
import com.cirava.app.domain.planner.ShoppingItemId
import com.cirava.app.domain.planner.ShoppingList
import com.cirava.app.domain.planner.ShoppingListId
import com.cirava.app.domain.planner.Task
import com.cirava.app.domain.planner.TaskId
import com.cirava.app.domain.planner.TaskState
import com.cirava.app.domain.planner.TimeWindow
import com.cirava.app.domain.planner.Venue
import com.cirava.app.domain.planner.VenueSource
import com.cirava.backend.persistence.Tx
import com.cirava.backend.persistence.instant
import com.cirava.backend.persistence.instantOrNull
import java.sql.ResultSet
import java.time.DayOfWeek
import java.time.Instant
import java.time.MonthDay
import java.time.ZoneId
import java.util.UUID

/**
 * Rows for the planner (V007, docs/adr/0044).
 *
 * Every read here is **bounded**. There is no "fetch the circle's planner": a calendar read
 * takes a window, a task read takes a state, and a list read takes its list. That is not
 * tidiness — it is the difference between a planner that stays fast for a family with
 * three years of history and one that gets slower every month.
 */
object PlannerStore {

    // ---- gatherings -------------------------------------------------------------------------------

    fun getGathering(tx: Tx, id: UUID, forUpdate: Boolean = false): Gathering? =
        tx.queryOne("SELECT * FROM gatherings WHERE id = ?" + if (forUpdate) " FOR UPDATE" else "", id) { it.toGathering() }

    /**
     * The circle's gatherings that could touch `[from, to]`: one-offs inside the window, plus
     * every recurring series, whose occurrences are computed by the domain on read. A series is
     * one row however long it runs.
     */
    fun gatheringsInWindow(tx: Tx, circleId: UUID, from: Instant, to: Instant): List<Gathering> =
        tx.query(
            """
            SELECT * FROM gatherings
            WHERE circle_id = ?
              AND (
                    (recur_freq IS NULL AND starts_at >= ? AND starts_at <= ?)
                 OR (recur_freq IS NOT NULL AND starts_at <= ? AND (recur_until IS NULL OR recur_until >= ?))
              )
            ORDER BY starts_at
            """.trimIndent(),
            circleId, from, to, to, from
        ) { it.toGathering() }

    fun insertGathering(tx: Tx, g: Gathering) {
        val r = g.recurrence
        tx.execute(
            """
            INSERT INTO gatherings (id, circle_id, host, title, notes, starts_at, ends_at, zone, all_day,
                                    venue_label, venue_lat, venue_lon, venue_address, venue_source,
                                    recur_freq, recur_interval, recur_by_weekday, recur_until, recur_count,
                                    lifecycle, visibility, created_at, updated_at, cancelled_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            UUID.fromString(g.id.value), UUID.fromString(g.circleId.value), UUID.fromString(g.host.value),
            g.title, g.notes, g.window.startsAt, g.window.endsAt, g.window.zone.id, g.window.allDay,
            g.venue?.label, g.venue?.coordinate?.latitude, g.venue?.coordinate?.longitude,
            g.venue?.address, g.venue?.source?.name,
            r?.freq?.name, r?.interval,
            // Null, not an empty array: the table's CHECK allows weekdays only on a weekly rule, and
            // a daily rule carrying an empty array is still carrying one.
            r?.byWeekday?.takeIf { it.isNotEmpty() }
                ?.let { days -> tx.connection.createArrayOf("smallint", days.map { it.value.toShort() }.toTypedArray()) },
            r?.until, r?.count,
            g.lifecycle.name, g.visibility.name, g.createdAt, g.updatedAt, g.cancelledAt
        )
    }

    /**
     * Writes an edited gathering, refusing the write when the row has moved on since [expectedUpdatedAt].
     * Returns whether it applied — a caller that ignored this would be exactly the silent
     * overwrite the version check exists to prevent.
     */
    fun updateGathering(tx: Tx, g: Gathering, expectedUpdatedAt: Instant?): Boolean {
        val sql = """
            UPDATE gatherings SET title = ?, notes = ?, starts_at = ?, ends_at = ?, zone = ?, all_day = ?,
                   venue_label = ?, venue_lat = ?, venue_lon = ?, venue_address = ?, venue_source = ?,
                   lifecycle = ?, visibility = ?, updated_at = ?, cancelled_at = ?,
                   reminder_sent_at = CASE WHEN starts_at = ? THEN reminder_sent_at END
            WHERE id = ?
        """.trimIndent() + if (expectedUpdatedAt != null) " AND updated_at = ?" else ""
        // Bound explicitly, nulls included: a null venue column is a real value here, and anything
        // that filtered nulls out would silently shift every later placeholder.
        val args = buildList<Any?> {
            addAll(listOf(g.title, g.notes, g.window.startsAt, g.window.endsAt, g.window.zone.id, g.window.allDay))
            addAll(listOf(g.venue?.label, g.venue?.coordinate?.latitude, g.venue?.coordinate?.longitude))
            addAll(listOf(g.venue?.address, g.venue?.source?.name))
            addAll(listOf(g.lifecycle.name, g.visibility.name, g.updatedAt, g.cancelledAt))
            add(g.window.startsAt) // moved to another time: its reminder is owed again
            add(UUID.fromString(g.id.value))
            expectedUpdatedAt?.let { add(it) }
        }
        return tx.execute(sql, *args.toTypedArray()) > 0
    }

    /**
     * Gatherings starting inside the reminder window that nobody has been reminded about, claimed
     * atomically: the UPDATE ... RETURNING is the lock, so two instances sweeping at the same
     * moment cannot both remind the same circle. Recurring series are excluded - reminding one
     * occurrence needs per-occurrence state, which is deferred with its reason in ADR 0044.
     */
    fun claimDueReminders(tx: Tx, now: Instant, until: Instant, limit: Int = 200): List<Gathering> =
        tx.query(
            """
            UPDATE gatherings SET reminder_sent_at = ?
            WHERE id IN (
                SELECT id FROM gatherings
                WHERE reminder_sent_at IS NULL AND lifecycle = 'Scheduled' AND recur_freq IS NULL
                  AND starts_at > ? AND starts_at <= ?
                ORDER BY starts_at
                LIMIT ?
                FOR UPDATE SKIP LOCKED
            )
            RETURNING *
            """.trimIndent(),
            now, now, until, limit
        ) { it.toGathering() }

    /**
     * Scheduled, non-recurring gatherings whose start falls in a window.
     *
     * Read-only on purpose: [claimDueReminders] marks a gathering as reminded, and an automation scan
     * that reused it would consume somebody's reminder. Idempotency for facts comes from the
     * execution key instead, which is where it belongs.
     *
     * `recur_freq IS NULL` matches the reminder query's scope. Expanding a series into its occurrences
     * is a separate piece of work and is recorded as one rather than approximated here.
     */
    fun gatheringsStartingBetween(tx: Tx, from: Instant, to: Instant, limit: Int = 200): List<Gathering> =
        tx.query(
            """SELECT * FROM gatherings
               WHERE lifecycle = 'Scheduled' AND recur_freq IS NULL AND starts_at > ? AND starts_at <= ?
               ORDER BY starts_at LIMIT ?""".trimIndent(),
            from, to, limit
        ) { it.toGathering() }

    fun deleteGatheringsCancelledBefore(tx: Tx, before: Instant): Int =
        tx.execute("DELETE FROM gatherings WHERE cancelled_at IS NOT NULL AND cancelled_at < ?", before)

    // ---- attendees --------------------------------------------------------------------------------

    fun attendees(tx: Tx, gatheringId: UUID): List<Attendee> =
        tx.query("SELECT * FROM gathering_attendees WHERE gathering_id = ? ORDER BY invited_at", gatheringId) { it.toAttendee() }

    fun attendee(tx: Tx, gatheringId: UUID, accountId: UUID): Attendee? =
        tx.queryOne("SELECT * FROM gathering_attendees WHERE gathering_id = ? AND account_id = ?", gatheringId, accountId) { it.toAttendee() }

    /**
     * Inviting someone already invited is a no-op, not a second invitation or an error. Returns 1
     * when the person was newly invited and 0 when they already were, so only a real invitation
     * is announced to them.
     */
    fun invite(tx: Tx, a: Attendee): Int =
        tx.execute(
            """
            INSERT INTO gathering_attendees (gathering_id, account_id, invited_at, rsvp, responded_at)
            VALUES (?, ?, ?, ?, ?) ON CONFLICT (gathering_id, account_id) DO NOTHING
            """.trimIndent(),
            UUID.fromString(a.gatheringId.value), UUID.fromString(a.accountId.value), a.invitedAt, a.rsvp.name, a.respondedAt
        )

    fun uninvite(tx: Tx, gatheringId: UUID, accountId: UUID): Int =
        tx.execute("DELETE FROM gathering_attendees WHERE gathering_id = ? AND account_id = ?", gatheringId, accountId)

    fun respond(tx: Tx, a: Attendee) {
        tx.execute(
            "UPDATE gathering_attendees SET rsvp = ?, responded_at = ? WHERE gathering_id = ? AND account_id = ?",
            a.rsvp.name, a.respondedAt, UUID.fromString(a.gatheringId.value), UUID.fromString(a.accountId.value)
        )
    }

    /** Every attendee row of a circle's gatherings in one read, for a calendar that shows counts. */
    fun attendeesOf(tx: Tx, gatheringIds: Collection<UUID>): Map<UUID, List<Attendee>> {
        if (gatheringIds.isEmpty()) return emptyMap()
        val array = tx.connection.createArrayOf("uuid", gatheringIds.toTypedArray())
        return tx.query("SELECT * FROM gathering_attendees WHERE gathering_id = ANY(?)", array) {
            UUID.fromString(it.getObject("gathering_id", UUID::class.java).toString()) to it.toAttendee()
        }.groupBy({ it.first }, { it.second })
    }

    // ---- arrival shares ---------------------------------------------------------------------------

    fun findShare(tx: Tx, gatheringId: UUID, granter: UUID): GatheringShareGrant? =
        tx.queryOne(
            "SELECT * FROM gathering_shares WHERE gathering_id = ? AND granter = ? ORDER BY created_at DESC, id DESC LIMIT 1",
            gatheringId, granter
        ) { it.toShare() }

    /**
     * One person's arrival shares across many gatherings, for a calendar read that would
     * otherwise ask the same question once per row. The latest per gathering, since that is
     * the one [com.cirava.app.domain.planner.GatheringGrantPolicy] has an opinion about.
     */
    fun sharesOf(tx: Tx, gatheringIds: Collection<UUID>, granter: UUID): Map<UUID, GatheringShareGrant> {
        if (gatheringIds.isEmpty()) return emptyMap()
        val array = tx.connection.createArrayOf("uuid", gatheringIds.toTypedArray())
        val rows = tx.query(
            """
            SELECT * FROM gathering_shares
            WHERE gathering_id = ANY(?) AND granter = ?
            ORDER BY created_at DESC, id DESC
            """.trimIndent(),
            array, granter
        ) { it.toShare() }
        val out = HashMap<UUID, GatheringShareGrant>()
        for (row in rows) out.putIfAbsent(UUID.fromString(row.gatheringId.value), row)
        return out
    }

    /**
     * Everybody's arrival share for one gathering, keyed by who granted it — the read behind the
     * attendee list, so that deciding about ten people is not ten round trips.
     *
     * The latest per person only. The evaluator still sees a real row per attendee and still
     * checks the gathering id on it: this batches the *lookup*, it does not batch the decision.
     */
    fun sharesIn(tx: Tx, gatheringId: UUID): Map<UUID, GatheringShareGrant> {
        val rows = tx.query(
            "SELECT * FROM gathering_shares WHERE gathering_id = ? ORDER BY created_at DESC, id DESC",
            gatheringId
        ) { it.toShare() }
        val out = HashMap<UUID, GatheringShareGrant>()
        for (row in rows) out.putIfAbsent(UUID.fromString(row.granter.value), row)
        return out
    }

    fun insertShare(tx: Tx, g: GatheringShareGrant) {
        tx.execute(
            "INSERT INTO gathering_shares (id, gathering_id, circle_id, granter, created_at, expires_at, state, revoked_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            UUID.fromString(g.id.value), UUID.fromString(g.gatheringId.value), UUID.fromString(g.circleId.value),
            UUID.fromString(g.granter.value), g.createdAt, g.expiresAt, g.state.name, g.revokedAt
        )
    }

    fun revokeShare(tx: Tx, gatheringId: UUID, granter: UUID, at: Instant): Int =
        tx.execute(
            "UPDATE gathering_shares SET state = 'Revoked', revoked_at = ? WHERE gathering_id = ? AND granter = ? AND state = 'Granted'",
            at, gatheringId, granter
        )

    fun expireDueShares(tx: Tx, now: Instant): Int =
        tx.execute("UPDATE gathering_shares SET state = 'Expired' WHERE state = 'Granted' AND expires_at IS NOT NULL AND expires_at <= ?", now)

    // ---- exceptions -------------------------------------------------------------------------------

    fun exceptions(tx: Tx, gatheringId: UUID): List<RecurrenceException> =
        tx.query("SELECT * FROM gathering_exceptions WHERE gathering_id = ?", gatheringId) { it.toException() }

    fun exceptionsOf(tx: Tx, gatheringIds: Collection<UUID>): Map<UUID, List<RecurrenceException>> {
        if (gatheringIds.isEmpty()) return emptyMap()
        val array = tx.connection.createArrayOf("uuid", gatheringIds.toTypedArray())
        return tx.query("SELECT * FROM gathering_exceptions WHERE gathering_id = ANY(?)", array) {
            UUID.fromString(it.getObject("gathering_id", UUID::class.java).toString()) to it.toException()
        }.groupBy({ it.first }, { it.second })
    }

    fun upsertException(tx: Tx, e: RecurrenceException, zone: ZoneId, at: Instant) {
        tx.execute(
            """
            INSERT INTO gathering_exceptions (gathering_id, original_start, moved_starts_at, moved_ends_at, cancelled, created_at)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT (gathering_id, original_start) DO UPDATE SET
                moved_starts_at = excluded.moved_starts_at, moved_ends_at = excluded.moved_ends_at,
                cancelled = excluded.cancelled
            """.trimIndent(),
            UUID.fromString(e.gatheringId.value), e.originalStart, e.movedTo?.startsAt, e.movedTo?.endsAt, e.cancelled, at
        )
    }

    // ---- tasks ------------------------------------------------------------------------------------

    fun getTask(tx: Tx, id: UUID, forUpdate: Boolean = false): Task? =
        tx.queryOne("SELECT * FROM tasks WHERE id = ?" + if (forUpdate) " FOR UPDATE" else "", id) { it.toTask() }

    /** Open tasks, newest deadline first; bounded by [limit] because a family list is read, not mined. */
    fun openTasks(tx: Tx, circleId: UUID, limit: Int = 200): List<Task> =
        tx.query(
            "SELECT * FROM tasks WHERE circle_id = ? AND state = 'Open' ORDER BY due_at NULLS LAST, created_at LIMIT ?",
            circleId, limit
        ) { it.toTask() }

    fun insertTask(tx: Tx, t: Task) {
        tx.execute(
            """
            INSERT INTO tasks (id, circle_id, creator, title, notes, assign_kind, assignee, due_at, state,
                               completed_by, completed_at, gathering_id, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (id) DO NOTHING
            """.trimIndent(),
            UUID.fromString(t.id.value), UUID.fromString(t.circleId.value), UUID.fromString(t.creator.value),
            t.title, t.notes, t.assignment.kindName(), t.assignment.memberUuid(), t.dueAt, t.state.name,
            t.completedBy?.let { UUID.fromString(it.value) }, t.completedAt,
            t.gatheringId?.let { UUID.fromString(it.value) }, t.createdAt, t.updatedAt
        )
    }

    fun updateTask(tx: Tx, t: Task, expectedUpdatedAt: Instant?): Boolean {
        val sql = """
            UPDATE tasks SET title = ?, notes = ?, assign_kind = ?, assignee = ?, due_at = ?, state = ?,
                   completed_by = ?, completed_at = ?, updated_at = ?
            WHERE id = ?
        """.trimIndent() + if (expectedUpdatedAt != null) " AND updated_at = ?" else ""
        val args = buildList<Any?> {
            addAll(listOf(t.title, t.notes, t.assignment.kindName(), t.assignment.memberUuid(), t.dueAt, t.state.name))
            addAll(listOf(t.completedBy?.let { UUID.fromString(it.value) }, t.completedAt, t.updatedAt))
            add(UUID.fromString(t.id.value))
            expectedUpdatedAt?.let { add(it) }
        }
        return tx.execute(sql, *args.toTypedArray()) > 0
    }

    fun deleteTask(tx: Tx, id: UUID): Int = tx.execute("DELETE FROM tasks WHERE id = ?", id)

    /** A member who leaves keeps nothing of theirs attached: their assignments become the circle's again. */
    fun unassignMember(tx: Tx, circleId: UUID, accountId: UUID): Int =
        tx.execute(
            "UPDATE tasks SET assign_kind = 'Unassigned', assignee = NULL WHERE circle_id = ? AND assignee = ?",
            circleId, accountId
        )

    // ---- shopping ---------------------------------------------------------------------------------

    fun lists(tx: Tx, circleId: UUID): List<ShoppingList> =
        tx.query("SELECT * FROM shopping_lists WHERE circle_id = ? AND NOT archived ORDER BY created_at", circleId) { it.toList() }

    fun getList(tx: Tx, id: UUID, forUpdate: Boolean = false): ShoppingList? =
        tx.queryOne("SELECT * FROM shopping_lists WHERE id = ?" + if (forUpdate) " FOR UPDATE" else "", id) { it.toList() }

    fun renameList(tx: Tx, l: ShoppingList): Int =
        tx.execute("UPDATE shopping_lists SET title = ?, updated_at = ? WHERE id = ?", l.title, l.updatedAt, UUID.fromString(l.id.value))

    /** Its items go with it (ON DELETE CASCADE). */
    fun deleteList(tx: Tx, id: UUID): Int = tx.execute("DELETE FROM shopping_lists WHERE id = ?", id)

    fun insertList(tx: Tx, l: ShoppingList) {
        tx.execute(
            "INSERT INTO shopping_lists (id, circle_id, creator, title, archived, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING",
            UUID.fromString(l.id.value), UUID.fromString(l.circleId.value), UUID.fromString(l.creator.value),
            l.title, l.archived, l.createdAt, l.updatedAt
        )
    }

    fun items(tx: Tx, listId: UUID): List<ShoppingItem> =
        tx.query("SELECT * FROM shopping_items WHERE list_id = ? ORDER BY created_at", listId) { it.toItem() }

    fun getItem(tx: Tx, id: UUID, forUpdate: Boolean = false): ShoppingItem? =
        tx.queryOne("SELECT * FROM shopping_items WHERE id = ?" + if (forUpdate) " FOR UPDATE" else "", id) { it.toItem() }

    fun insertItem(tx: Tx, i: ShoppingItem) {
        tx.execute(
            """
            INSERT INTO shopping_items (id, list_id, name, quantity, notes, category, assign_kind, assignee,
                                        completed_by, completed_at, added_by, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING
            """.trimIndent(),
            UUID.fromString(i.id.value), UUID.fromString(i.listId.value), i.name, i.quantity, i.notes, i.category,
            i.assignment.kindName(), i.assignment.memberUuid(),
            i.completedBy?.let { UUID.fromString(it.value) }, i.completedAt,
            UUID.fromString(i.addedBy.value), i.createdAt, i.updatedAt
        )
    }

    fun updateItem(tx: Tx, i: ShoppingItem) {
        tx.execute(
            """
            UPDATE shopping_items SET name = ?, quantity = ?, notes = ?, category = ?, assign_kind = ?,
                   assignee = ?, completed_by = ?, completed_at = ?, updated_at = ? WHERE id = ?
            """.trimIndent(),
            i.name, i.quantity, i.notes, i.category, i.assignment.kindName(), i.assignment.memberUuid(),
            i.completedBy?.let { UUID.fromString(it.value) }, i.completedAt, i.updatedAt, UUID.fromString(i.id.value)
        )
    }

    fun deleteItem(tx: Tx, id: UUID): Int = tx.execute("DELETE FROM shopping_items WHERE id = ?", id)

    // ---- birthdays and announcements ----------------------------------------------------------------

    fun birthdays(tx: Tx, circleId: UUID): List<Birthday> =
        tx.query("SELECT * FROM birthdays WHERE circle_id = ? ORDER BY month, day", circleId) { it.toBirthday() }

    fun insertBirthday(tx: Tx, b: Birthday) {
        val subject = b.subject
        tx.execute(
            """
            INSERT INTO birthdays (id, circle_id, subject_account, subject_name, month, day, year, note, remind,
                                   added_by, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING
            """.trimIndent(),
            UUID.fromString(b.id.value), UUID.fromString(b.circleId.value),
            (subject as? BirthdaySubject.Member)?.let { UUID.fromString(it.accountId.value) },
            (subject as? BirthdaySubject.Person)?.name,
            b.day.monthValue.toShort(), b.day.dayOfMonth.toShort(), b.year, b.note, b.remind,
            UUID.fromString(b.addedBy.value), b.createdAt, b.updatedAt
        )
    }

    fun deleteBirthday(tx: Tx, id: UUID): Int = tx.execute("DELETE FROM birthdays WHERE id = ?", id)

    /** The circle's live announcements, newest first and bounded. Expired ones simply do not appear. */
    fun announcements(tx: Tx, circleId: UUID, now: Instant, limit: Int = 50): List<Announcement> =
        tx.query(
            "SELECT * FROM announcements WHERE circle_id = ? AND (expires_at IS NULL OR expires_at > ?) ORDER BY posted_at DESC LIMIT ?",
            circleId, now, limit
        ) { it.toAnnouncement() }

    /** Returns 1 for a new announcement and 0 for a retried post of the same id. */
    fun insertAnnouncement(tx: Tx, a: Announcement): Int =
        tx.execute(
            "INSERT INTO announcements (id, circle_id, author, body, posted_at, expires_at) VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING",
            UUID.fromString(a.id.value), UUID.fromString(a.circleId.value), UUID.fromString(a.author.value),
            a.body, a.postedAt, a.expiresAt
        )

    fun deleteAnnouncement(tx: Tx, id: UUID): Int = tx.execute("DELETE FROM announcements WHERE id = ?", id)

    /** Drops what has stopped being true: expired announcements and long-cancelled gatherings. */
    fun runUpkeep(tx: Tx, now: Instant, cancelledBefore: Instant): Upkeep = Upkeep(
        sharesExpired = expireDueShares(tx, now),
        announcementsDropped = tx.execute("DELETE FROM announcements WHERE expires_at IS NOT NULL AND expires_at <= ?", now),
        gatheringsDropped = deleteGatheringsCancelledBefore(tx, cancelledBefore)
    )

    data class Upkeep(val sharesExpired: Int, val announcementsDropped: Int, val gatheringsDropped: Int)

    // ---- mappers ----------------------------------------------------------------------------------

    private fun Assignment.kindName(): String = when (this) {
        is Assignment.Member -> "Member"
        Assignment.WholeCircle -> "WholeCircle"
        Assignment.Unassigned -> "Unassigned"
    }

    private fun Assignment.memberUuid(): UUID? = (this as? Assignment.Member)?.let { UUID.fromString(it.accountId.value) }

    private fun assignmentOf(kind: String, assignee: UUID?): Assignment = when (kind) {
        "Member" -> assignee?.let { Assignment.Member(AccountId(it.toString())) } ?: Assignment.Unassigned
        "WholeCircle" -> Assignment.WholeCircle
        else -> Assignment.Unassigned
    }

    private fun ResultSet.toGathering(): Gathering {
        val venueLabel = getString("venue_label")
        val lat = getDouble("venue_lat").takeUnless { wasNull() }
        val lon = getDouble("venue_lon").takeUnless { wasNull() }
        val freq = getString("recur_freq")
        val weekdays = (getArray("recur_by_weekday")?.array as? Array<*>)
            ?.mapNotNull { (it as? Number)?.toInt()?.let(DayOfWeek::of) }?.toSet().orEmpty()
        return Gathering(
            id = GatheringId(getObject("id", UUID::class.java).toString()),
            circleId = CircleId(getObject("circle_id", UUID::class.java).toString()),
            host = AccountId(getObject("host", UUID::class.java).toString()),
            title = getString("title"),
            notes = getString("notes"),
            window = TimeWindow(
                startsAt = instant("starts_at"),
                endsAt = instantOrNull("ends_at"),
                zone = ZoneId.of(getString("zone")),
                allDay = getBoolean("all_day")
            ),
            venue = if (venueLabel != null && lat != null && lon != null) Venue(
                label = venueLabel, coordinate = Coordinate(lat, lon), address = getString("venue_address"),
                source = VenueSource.valueOf(getString("venue_source"))
            ) else null,
            recurrence = freq?.let {
                Recurrence(
                    freq = RecurrenceFrequency.valueOf(it),
                    interval = getInt("recur_interval"),
                    byWeekday = weekdays,
                    until = instantOrNull("recur_until"),
                    count = getInt("recur_count").takeUnless { _ -> wasNull() }
                )
            },
            lifecycle = GatheringLifecycle.valueOf(getString("lifecycle")),
            visibility = GatheringVisibility.valueOf(getString("visibility")),
            createdAt = instant("created_at"),
            updatedAt = instant("updated_at"),
            cancelledAt = instantOrNull("cancelled_at")
        )
    }

    private fun ResultSet.toAttendee() = Attendee(
        gatheringId = GatheringId(getObject("gathering_id", UUID::class.java).toString()),
        accountId = AccountId(getObject("account_id", UUID::class.java).toString()),
        invitedAt = instant("invited_at"),
        rsvp = Rsvp.valueOf(getString("rsvp")),
        respondedAt = instantOrNull("responded_at")
    )

    private fun ResultSet.toShare() = GatheringShareGrant(
        id = GatheringGrantId(getObject("id", UUID::class.java).toString()),
        granter = AccountId(getObject("granter", UUID::class.java).toString()),
        circleId = CircleId(getObject("circle_id", UUID::class.java).toString()),
        gatheringId = GatheringId(getObject("gathering_id", UUID::class.java).toString()),
        createdAt = instant("created_at"),
        expiresAt = instantOrNull("expires_at"),
        state = GatheringGrantState.valueOf(getString("state")),
        revokedAt = instantOrNull("revoked_at")
    )

    private fun ResultSet.toException(): RecurrenceException {
        val movedStart = instantOrNull("moved_starts_at")
        return RecurrenceException(
            gatheringId = GatheringId(getObject("gathering_id", UUID::class.java).toString()),
            originalStart = instant("original_start"),
            movedTo = movedStart?.let {
                TimeWindow(startsAt = it, endsAt = instantOrNull("moved_ends_at"), zone = ZoneId.of("UTC"))
            },
            cancelled = getBoolean("cancelled")
        )
    }

    private fun ResultSet.toTask() = Task(
        id = TaskId(getObject("id", UUID::class.java).toString()),
        circleId = CircleId(getObject("circle_id", UUID::class.java).toString()),
        creator = AccountId(getObject("creator", UUID::class.java).toString()),
        title = getString("title"),
        notes = getString("notes"),
        assignment = assignmentOf(getString("assign_kind"), getObject("assignee", UUID::class.java)),
        dueAt = instantOrNull("due_at"),
        state = TaskState.valueOf(getString("state")),
        completedBy = getObject("completed_by", UUID::class.java)?.let { AccountId(it.toString()) },
        completedAt = instantOrNull("completed_at"),
        gatheringId = getObject("gathering_id", UUID::class.java)?.let { GatheringId(it.toString()) },
        createdAt = instant("created_at"),
        updatedAt = instant("updated_at")
    )

    private fun ResultSet.toList() = ShoppingList(
        id = ShoppingListId(getObject("id", UUID::class.java).toString()),
        circleId = CircleId(getObject("circle_id", UUID::class.java).toString()),
        creator = AccountId(getObject("creator", UUID::class.java).toString()),
        title = getString("title"),
        archived = getBoolean("archived"),
        createdAt = instant("created_at"),
        updatedAt = instant("updated_at")
    )

    private fun ResultSet.toItem() = ShoppingItem(
        id = ShoppingItemId(getObject("id", UUID::class.java).toString()),
        listId = ShoppingListId(getObject("list_id", UUID::class.java).toString()),
        name = getString("name"),
        quantity = getString("quantity"),
        notes = getString("notes"),
        category = getString("category"),
        assignment = assignmentOf(getString("assign_kind"), getObject("assignee", UUID::class.java)),
        completedBy = getObject("completed_by", UUID::class.java)?.let { AccountId(it.toString()) },
        completedAt = instantOrNull("completed_at"),
        addedBy = AccountId(getObject("added_by", UUID::class.java).toString()),
        createdAt = instant("created_at"),
        updatedAt = instant("updated_at")
    )

    private fun ResultSet.toBirthday() = Birthday(
        id = BirthdayId(getObject("id", UUID::class.java).toString()),
        circleId = CircleId(getObject("circle_id", UUID::class.java).toString()),
        subject = getObject("subject_account", UUID::class.java)
            ?.let { BirthdaySubject.Member(AccountId(it.toString())) }
            ?: BirthdaySubject.Person(getString("subject_name")),
        day = MonthDay.of(getShort("month").toInt(), getShort("day").toInt()),
        year = getInt("year").takeUnless { wasNull() },
        note = getString("note"),
        remind = getBoolean("remind"),
        addedBy = AccountId(getObject("added_by", UUID::class.java).toString()),
        createdAt = instant("created_at"),
        updatedAt = instant("updated_at")
    )

    private fun ResultSet.toAnnouncement() = Announcement(
        id = AnnouncementId(getObject("id", UUID::class.java).toString()),
        circleId = CircleId(getObject("circle_id", UUID::class.java).toString()),
        author = AccountId(getObject("author", UUID::class.java).toString()),
        body = getString("body"),
        postedAt = instant("posted_at"),
        expiresAt = instantOrNull("expires_at")
    )
}
