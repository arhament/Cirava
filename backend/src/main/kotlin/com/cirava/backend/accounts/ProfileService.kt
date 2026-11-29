package com.cirava.backend.accounts

import com.cirava.backend.persistence.Db
import com.cirava.backend.persistence.Tx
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
        // Removing a name is always allowed; choosing one is not while a moderator's restriction lasts (2026-11-29).
        if (name != null && db.read { tx -> com.cirava.backend.trust.Restrictions.active(tx, actor, clock.instant()) }) return Outcome.Invalid("Your account can't change its name right now.")
        db.transaction { tx -> tx.execute("UPDATE accounts SET display_name = ?, updated_at = ? WHERE id = ?", name, clock.instant(), actor) }
        return Outcome.Ok(name)
    }

    /** The names [actor] may see now: their own, and those of the people described above who chose one. */
    suspend fun visibleNames(actor: UUID): Map<UUID, String> = db.read { tx ->
        tx.query(
            "SELECT DISTINCT a.id, a.display_name FROM accounts a WHERE a.display_name IS NOT NULL AND $VISIBLE_TO",
            actor, actor, actor, actor
        ) { it.getObject("id", UUID::class.java) to it.getString("display_name") }.toMap()
    }

    // ---- photos (2026-11-29): the same people as the name, nobody else ---------------------------------------------

    sealed interface PhotoOutcome {
        data class Ok(val version: Long) : PhotoOutcome
        data class Invalid(val message: String) : PhotoOutcome
    }

    /** Who among the people [actor] may see has a photo, with its version. */
    suspend fun visiblePhotos(actor: UUID): Map<UUID, Long> = db.read { tx ->
        tx.query(
            "SELECT a.id, p.version FROM accounts a JOIN profile_photos p ON p.account_id = a.id WHERE $VISIBLE_TO AND NOT EXISTS (SELECT 1 FROM blocks bl WHERE bl.blocker_id = a.id AND bl.blocked_id = ?)",
            actor, actor, actor, actor, actor
        ) { it.getObject("id", UUID::class.java) to it.getLong("version") }.toMap()
    }

    /** [subject]'s photo for [actor], or null: none, or not [actor]'s to see (the two look the same). */
    suspend fun photo(actor: UUID, subject: UUID): Pair<Long, ByteArray>? = db.read { tx -> photoFor(tx, actor, subject) }

    fun photoFor(tx: Tx, actor: UUID, subject: UUID): Pair<Long, ByteArray>? =
        tx.queryOne(
            "SELECT p.version, p.content FROM accounts a JOIN profile_photos p ON p.account_id = a.id WHERE a.id = ? AND $VISIBLE_TO AND NOT EXISTS (SELECT 1 FROM blocks bl WHERE bl.blocker_id = a.id AND bl.blocked_id = ?)",
            subject, actor, actor, actor, actor, actor
        ) { it.getLong("version") to it.getBytes("content") }

    /** Whether [actor] may see [subject] at all (the name rule, docs/adr/0053), named or not (2026-11-29). */
    fun canSee(tx: Tx, actor: UUID, subject: UUID): Boolean =
        tx.queryOne("SELECT 1 FROM accounts a WHERE a.id = ? AND $VISIBLE_TO", subject, actor, actor, actor, actor) { it.getInt(1) } != null

    /** [subject]'s display name as [actor] may see it, or null. */
    fun nameFor(tx: Tx, actor: UUID, subject: UUID): String? =
        tx.queryOne(
            "SELECT a.display_name FROM accounts a WHERE a.id = ? AND a.display_name IS NOT NULL AND $VISIBLE_TO",
            subject, actor, actor, actor, actor
        ) { it.getString(1) }

    /** Replaces [actor]'s photo with [raw], re-encoded here: square, [PHOTO_SIDE] pixels, no metadata. */
    suspend fun setPhoto(actor: UUID, raw: ByteArray): PhotoOutcome {
        if (db.read { tx -> com.cirava.backend.trust.Restrictions.active(tx, actor, clock.instant()) }) return PhotoOutcome.Invalid("Your account can't add a photo right now.")
        val clean = ProfilePhotos.normalize(raw) ?: return PhotoOutcome.Invalid("That photo can't be used. Choose a JPEG or PNG picture.")
        val now = clock.instant()
        val version = db.transaction { tx ->
            tx.queryOne(
                """INSERT INTO profile_photos (account_id, content, version, updated_at) VALUES (?, ?, 1, ?)
                   ON CONFLICT (account_id) DO UPDATE SET content = EXCLUDED.content, version = profile_photos.version + 1, updated_at = EXCLUDED.updated_at
                   RETURNING version""",
                actor, clean, now
            ) { it.getLong(1) }!!
        }
        return PhotoOutcome.Ok(version)
    }

    suspend fun removePhoto(actor: UUID): Unit = db.transaction { tx -> tx.execute("DELETE FROM profile_photos WHERE account_id = ?", actor) }

    private companion object {
        /**
         * Who [a] is visible to: the actor themself, active circle-mates in an active circle, a pending member's owner
         * or admin, and a person asked to be their emergency contact until they decline. Four actor parameters.
         */
        const val VISIBLE_TO = """a.state = 'active' AND (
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
            )"""
    }
}

/** Server-side re-encoding of a profile photo (2026-11-29). Pure, so it is tested without a database. */
object ProfilePhotos {
    const val PHOTO_SIDE = 256
    const val MAX_UPLOAD_BYTES = 200 * 1024
    private const val MIN_SIDE = 32
    private const val MAX_SIDE = 4096

    /**
     * A centred square crop of [raw] scaled to [PHOTO_SIDE], as a fresh JPEG; null when [raw] is not a picture
     * this accepts. Decoding and re-encoding drops every metadata block (EXIF, GPS, comments) the upload carried.
     */
    fun normalize(raw: ByteArray): ByteArray? {
        if (raw.size < 100 || raw.size > MAX_UPLOAD_BYTES) return null
        val jpeg = raw[0] == 0xFF.toByte() && raw[1] == 0xD8.toByte()
        val png = raw[0] == 0x89.toByte() && raw[1] == 0x50.toByte() && raw[2] == 0x4E.toByte() && raw[3] == 0x47.toByte()
        if (!jpeg && !png) return null
        val source = runCatching { javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(raw)) }.getOrNull() ?: return null
        if (source.width !in MIN_SIDE..MAX_SIDE || source.height !in MIN_SIDE..MAX_SIDE) return null
        val side = minOf(source.width, source.height)
        val square = source.getSubimage((source.width - side) / 2, (source.height - side) / 2, side, side)
        val out = java.awt.image.BufferedImage(PHOTO_SIDE, PHOTO_SIDE, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        try {
            g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g.color = java.awt.Color.WHITE
            g.fillRect(0, 0, PHOTO_SIDE, PHOTO_SIDE)
            g.drawImage(square, 0, 0, PHOTO_SIDE, PHOTO_SIDE, null)
        } finally { g.dispose() }
        val writer = javax.imageio.ImageIO.getImageWritersByFormatName("jpeg").next()
        val bytes = java.io.ByteArrayOutputStream()
        try {
            javax.imageio.ImageIO.createImageOutputStream(bytes).use { stream ->
                writer.output = stream
                val params = writer.defaultWriteParam.apply { compressionMode = javax.imageio.ImageWriteParam.MODE_EXPLICIT; compressionQuality = 0.85f }
                writer.write(null, javax.imageio.IIOImage(out, null, null), params)
            }
        } finally { writer.dispose() }
        return bytes.toByteArray()
    }
}
