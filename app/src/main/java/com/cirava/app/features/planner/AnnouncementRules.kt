package com.cirava.app.features.planner

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.planner.Announcement
import java.time.Duration
import java.time.Instant

/** How long a notice stays true. Chosen up front, because most of them stop being true. */
enum class AnnouncementLifetime(@androidx.annotation.StringRes val label: Int, val duration: Duration?) {
    Today(com.cirava.app.R.string.announcements_lifetime_today, Announcement.DEFAULT_LIFETIME),
    ThisWeek(com.cirava.app.R.string.announcements_lifetime_this_week, Duration.ofDays(7)),
    UntilRemoved(com.cirava.app.R.string.announcements_lifetime_until_removed, null);

    fun expiry(now: Instant): Instant? = duration?.let { now.plus(it) }
}

/**
 * The decisions the announcements screen makes, out of the composable so they can be checked on the
 * JVM: what is still showing, who may take a notice down, and when Post can work.
 */
object AnnouncementRules {

    /** What is still true, newest first. An expired notice disappears on screen as well as on the server. */
    fun live(all: List<Announcement>, now: Instant): List<Announcement> =
        all.filter { it.isVisibleAt(now) }.sortedByDescending { it.postedAt }

    /** The author takes theirs down; an owner or admin may take down anybody's (the server's rule, mirrored). */
    fun canRemove(announcement: Announcement, me: AccountId?, canManage: Boolean): Boolean =
        (me != null && announcement.author == me) || canManage

    /**
     * Whether Post would do anything. Disabled rather than silently ignored: the old button accepted a
     * tap with no circle, or while the last post was still on its way, and nothing happened.
     */
    fun canPost(body: String, ui: PlannerUi): Boolean =
        body.isNotBlank() && body.trim().length <= Announcement.MAX_BODY_LENGTH &&
            ui.available && ui.selected != null && ui.sync != SyncState.Saving

}
