package com.cirava.app.domain.planner

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import java.time.Duration
import java.time.Instant

@JvmInline
value class AnnouncementId(val value: String) {
    init {
        require(value.isNotBlank()) { "AnnouncementId must not be blank" }
    }
}

/**
 * One thing somebody wants the circle to know: "dinner is at 7", "school is closed
 * tomorrow" (docs/adr/0044).
 *
 * **Why this is not a message.** Cirava already has conversations (ADR 0028), and this
 * is deliberately not one of them. An announcement is broadcast, not discussion: it has
 * one author and no thread, it is read at a glance rather than replied to, and it
 * *expires*. Putting it in a conversation would mean a family's practical notices scroll
 * away under chat, and a conversation's history would keep them long after they stopped
 * being true. Where discussion is wanted, the gathering or the announcement links to the
 * circle's conversation — the two are joined, not merged.
 *
 * It is also **not urgent**. Announcements ride the ordinary notification path at normal
 * priority; safety alerts keep the channel that interrupts people, and a product where
 * "dinner is at 7" arrives like an emergency teaches its users to ignore emergencies.
 */
data class Announcement(
    val id: AnnouncementId,
    val circleId: CircleId,
    val author: AccountId,
    val body: String,
    val postedAt: Instant,
    /** When it stops being shown. Null means it stays until somebody removes it. */
    val expiresAt: Instant? = null
) {
    init {
        require(body.isNotBlank() && body.length <= MAX_BODY_LENGTH) {
            "an announcement is 1 to $MAX_BODY_LENGTH characters"
        }
        require(expiresAt == null || expiresAt.isAfter(postedAt)) { "expiresAt must be after postedAt" }
    }

    fun isVisibleAt(now: Instant): Boolean = expiresAt == null || now.isBefore(expiresAt)

    /** The body is the circle's own words; it does not go to a log. */
    override fun toString(): String =
        "Announcement(id=${id.value}, circleId=${circleId.value}, expires=${expiresAt != null})"

    companion object {
        const val MAX_BODY_LENGTH = 500

        /** What "for today" means when somebody picks it, in the circle's own reckoning. */
        val DEFAULT_LIFETIME: Duration = Duration.ofHours(24)
    }
}
