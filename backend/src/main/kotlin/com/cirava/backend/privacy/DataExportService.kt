package com.cirava.backend.privacy

import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.Tx
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Clock
import java.util.UUID

/**
 * The person's own data, as one document (docs/adr/0051 decision 2).
 *
 * Every section names its columns: nothing is exported by `SELECT *`, so a hash, a key or a token can
 * never slip in because a column was added. Each query is keyed by the account the session resolved
 * to and returns only rows that are that person's — another person's message is not in it, even in a
 * conversation they shared.
 */
class DataExportService(private val db: Db, private val clock: Clock) {

    suspend fun export(actor: UUID): JsonObject = db.read { tx ->
        buildJsonObject {
            put("format", FORMAT)
            put("generatedAt", clock.instant().toString())
            put("about", ABOUT)
            put("sections", JsonObject(SECTIONS.associate { s -> s.name to rows(tx, s.sql, actor, s.parameters) }))
        }
    }

    /** How many rows each section holds now, for the privacy screen (decision 4). */
    suspend fun counts(actor: UUID): Map<String, Int> = db.read { tx ->
        SECTIONS.associate { s -> s.name to (rows(tx, s.sql, actor, s.parameters) as? JsonArray)?.size.let { it ?: 0 } }
    }

    private fun rows(tx: Tx, sql: String, actor: UUID, parameters: Int): JsonElement {
        val text = tx.queryOne("SELECT coalesce(json_agg(t), '[]'::json)::text FROM ($sql) t", *Array(parameters) { actor }) { it.getString(1) } ?: "[]"
        return json.parseToJsonElement(text)
    }

    private class Section(val name: String, val sql: String) {
        /** How many times the actor's id is bound: one per `?`. */
        val parameters: Int = sql.count { it == '?' }
    }

    companion object {
        const val FORMAT = "cirava-export-1"
        private const val ABOUT = "Everything Cirava's server holds that is yours. Times are UTC. Locations are WGS84 degrees. " +
            "Not included: hashes of sign-in codes and tokens, passkey key material, push delivery tokens, and anything that is another person's."
        private val json = Json

        private val SECTIONS = listOf(
            Section("account", "SELECT id, email, display_name, state, created_at, email_verified_at, deletion_requested_at, deletion_scheduled_for FROM accounts WHERE id = ?"),
            // Reports you made (2026-11-29): what, why, your words and where it stands. Not the evidence copy, and never
            // reports about you (that would name the reporter).
            // People you blocked (2026-11-29). Never in the blocked person's export.
            Section("peopleYouBlocked", "SELECT blocked_id, created_at FROM blocks WHERE blocker_id = ? ORDER BY created_at"),
            // Moderation decisions about your own account (owner R-3, 29 Nov 2026): what, the general reason, until when,
            // when. Never the report, the reporter, the evidence, the moderator or a private note; never "dismissed"
            // or "escalated" (that a report about you exists is not yours to learn from your export).
            Section("moderationDecisionsAboutYou", "SELECT action, reason, until_at, created_at FROM moderation_actions WHERE account_id = ? AND action IN ('Warn', 'RemovePhoto', 'ResetName', 'Restrict', 'LiftRestriction', 'Suspend', 'Unsuspend') ORDER BY created_at"),
            Section("termsAccepted", "SELECT version, accepted_at FROM terms_acceptances WHERE account_id = ? ORDER BY accepted_at"),
            Section("reportsYouMade", "SELECT target, reason, details, status, created_at, closed_at FROM reports WHERE reporter_id = ? ORDER BY created_at"),
            // Your photo as the server keeps it (2026-11-29), base64 JPEG.
            Section("profilePhoto", "SELECT version, updated_at, encode(content, 'base64') AS jpeg_base64 FROM profile_photos WHERE account_id = ?"),
            Section("devices", "SELECT device_id, name, platform, app_version, first_seen_at, last_seen_at FROM devices WHERE account_id = ? ORDER BY first_seen_at"),
            Section("sessions", "SELECT id, device_id, method, created_at, last_seen_at, revoked_at, revoked_reason FROM sessions WHERE account_id = ? ORDER BY created_at"),
            Section("passkeys", "SELECT name, aaguid, transports, backup_eligible, backed_up, created_at, last_used_at FROM passkey_credentials WHERE account_id = ? ORDER BY created_at"),
            Section("securityEvents", "SELECT kind, at, device_id, method FROM audit_events WHERE account_id = ? ORDER BY seq"),
            Section("pushRegistrations", "SELECT platform, registered_at, updated_at FROM push_tokens WHERE account_id = ?"),
            Section("circles", "SELECT m.circle_id, c.display_name, c.kind, m.role, m.state, m.since FROM memberships m JOIN circles c ON c.id = m.circle_id WHERE m.account_id = ? ORDER BY m.since"),
            Section("circleEventsAboutYou", "SELECT circle_id, kind, at, actor, member, role_from, role_to, membership_state FROM circle_events WHERE actor = ? OR member = ? ORDER BY at"),
            Section("invitationsSent", "SELECT circle_id, recipient, created_at, expires_at, state, uses, max_uses FROM invitations WHERE inviter = ? ORDER BY created_at"),
            Section("locationSharing", "SELECT circle_id, granter, recipient, scope, state, created_at, expires_at, revoked_at FROM location_grants WHERE granter = ? OR recipient = ? ORDER BY created_at"),
            Section("latestLocation", "SELECT ST_Y(point::geometry) AS latitude, ST_X(point::geometry) AS longitude, accuracy_m, precision, source, mocked, captured_at, received_at, device_id, activity, activity_certainty, activity_at, battery_percent, battery_charging, battery_at FROM latest_locations WHERE account_id = ?"),
            Section("locationHistory", "SELECT ST_Y(point::geometry) AS latitude, ST_X(point::geometry) AS longitude, accuracy_m, precision, source, mocked, captured_at, received_at, device_id FROM location_history WHERE account_id = ? ORDER BY captured_at"),
            Section("locationAccessLog", "SELECT actor, circle_id, action, at FROM location_audit WHERE subject = ? ORDER BY seq"),
            Section("trips", "SELECT id, state, travel_mode, destination_label, started_at, updated_at, ended_at, eta_at, eta_source, eta_computed_at FROM trips WHERE account_id = ? ORDER BY started_at"),
            Section("tripShares", "SELECT trip_id, circle_id, state, created_at, expires_at, revoked_at FROM trip_shares WHERE granter = ? ORDER BY created_at"),
            Section("gatheringsHosted", "SELECT id, circle_id, title, notes, starts_at, ends_at, zone, all_day, venue_label, venue_lat, venue_lon, venue_address, lifecycle, created_at, cancelled_at FROM gatherings WHERE host = ? ORDER BY starts_at"),
            Section("gatheringResponses", "SELECT gathering_id, invited_at, rsvp, responded_at FROM gathering_attendees WHERE account_id = ?"),
            Section("gatheringShares", "SELECT gathering_id, circle_id, state, created_at, expires_at, revoked_at FROM gathering_shares WHERE granter = ?"),
            Section("tasks", "SELECT id, circle_id, title, notes, assign_kind, due_at, state, created_at, completed_at, (creator = ?) AS created_by_you FROM tasks WHERE creator = ? OR assignee = ? OR completed_by = ? ORDER BY created_at"),
            Section("shoppingLists", "SELECT id, circle_id, title, archived, created_at FROM shopping_lists WHERE creator = ? ORDER BY created_at"),
            Section("shoppingItems", "SELECT id, list_id, name, quantity, notes, created_at, completed_at FROM shopping_items WHERE added_by = ? OR assignee = ? OR completed_by = ? ORDER BY created_at"),
            Section("birthdays", "SELECT id, circle_id, subject_name, month, day, year, note, (added_by = ?) AS added_by_you FROM birthdays WHERE added_by = ? OR subject_account = ?"),
            Section("announcements", "SELECT id, circle_id, body, posted_at, expires_at FROM announcements WHERE author = ? ORDER BY posted_at"),
            Section("conversations", "SELECT conversation_id, state, joined_at, left_at, last_read_at, share_read_receipts FROM conversation_members WHERE account_id = ?"),
            Section("messagesYouWrote", "SELECT id, conversation_id, body, created_at, edited_at, deleted_at FROM messages WHERE sender_id = ? ORDER BY created_at"),
            Section("reactions", "SELECT message_id, emoji, created_at FROM message_reactions WHERE account_id = ?"),
            Section("safetySessions", "SELECT id, circle_id, kind, journey_label, note, created_at, expected_until, state, ended_at FROM safety_sessions WHERE subject_id = ? ORDER BY created_at"),
            Section("safetyAlerts", "SELECT id, circle_id, cause, created_at, state, resolved_at, resolution FROM safety_alerts WHERE subject_id = ? ORDER BY created_at"),
            Section("safetyAcknowledgements", "SELECT alert_id, acknowledged_at FROM safety_acknowledgements WHERE account_id = ?"),
            Section("emergencyContacts", "SELECT id, display_name, phone, email, position, verification, verified_at, created_at FROM emergency_contacts WHERE owner_id = ? ORDER BY position"),
            Section("listedYouAsContact", "SELECT owner_id, verification, verified_at, created_at FROM emergency_contacts WHERE account_id = ?"),
            Section("drivingSummaries", "SELECT id, started_at, ended_at, duration_seconds, distance_meters, certainty FROM driving_summaries WHERE account_id = ? ORDER BY started_at"),
            Section("drivingPresence", "SELECT circle_id, active, since, updated_at FROM driving_presence WHERE account_id = ?"),
            Section("automations", "SELECT id, circle_id, trigger_type, definition, enabled, version, created_at, updated_at FROM automations WHERE owner = ? ORDER BY created_at"),
            Section("automationRuns", "SELECT e.automation_id, e.version, e.outcome, e.at FROM automation_executions e JOIN automations a ON a.id = e.automation_id WHERE a.owner = ? ORDER BY e.at"),
            Section("calls", "SELECT id, conversation_id, (caller = ?) AS you_called, media, state, created_at, answered_at, ended_at, (ended_by = ?) AS you_ended FROM calls WHERE caller = ? OR callee = ? ORDER BY created_at"),
            Section("assistantToolCalls", "SELECT circle_id, tool, outcome, called_at FROM assistant_tool_calls WHERE account_id = ? ORDER BY called_at"),
            // The purchase token is a credential for the purchase, like a session token: not exported.
            Section("membership", "SELECT product_id, state, expires_at, auto_renewing, test_purchase, family_circle_id, created_at, updated_at FROM billing_purchases WHERE account_id = ? ORDER BY created_at")
        )
    }
}
