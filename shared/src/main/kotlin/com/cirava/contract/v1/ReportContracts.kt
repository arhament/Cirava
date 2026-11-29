package com.cirava.contract.v1

import kotlinx.serialization.Serializable

/**
 * Reporting (docs/security/trust-and-safety-audit.md, 2026-11-29). A person reports another person, one of their
 * messages, their profile photo or their name. The reported person is never told who reported them; nobody but the
 * moderator ever reads a report.
 */
object ReportTargets {
    const val PERSON = "Person"
    const val MESSAGE = "Message"
    const val PROFILE_PHOTO = "ProfilePhoto"
    const val DISPLAY_NAME = "DisplayName"
    val ALL = listOf(PERSON, MESSAGE, PROFILE_PHOTO, DISPLAY_NAME)
}

object ReportReasons {
    const val HARASSMENT = "Harassment"
    const val THREATS = "Threats"
    const val ABUSIVE_CONTENT = "AbusiveContent"
    const val SPAM = "Spam"
    const val IMPERSONATION = "Impersonation"
    const val INAPPROPRIATE_PHOTO = "InappropriatePhoto"
    const val SAFETY_CONCERN = "SafetyConcern"
    const val OTHER = "Other"
    val ALL = listOf(HARASSMENT, THREATS, ABUSIVE_CONTENT, SPAM, IMPERSONATION, INAPPROPRIATE_PHOTO, SAFETY_CONCERN, OTHER)
}

object ReportStatuses {
    const val SUBMITTED = "Submitted"
    const val UNDER_REVIEW = "UnderReview"
    const val ACTIONED = "Actioned"
    const val DISMISSED = "Dismissed"
}

object ReportLimits {
    const val MAX_DETAILS = 1_000

    /** A closed report, its evidence copy and the reporter's id are deleted this long after closing (owner, R1). */
    const val CLOSED_RETENTION_DAYS = 180L
}

object TrustReasons {
    const val REPORT_INVALID = "ReportInvalid"
    const val REPORT_TARGET_NOT_FOUND = "ReportTargetNotFound"
}

/**
 * [clientReportId] makes a retry the same report. [accountId] names the person (every target);
 * [conversationId] and [messageId] (the message's client id) name a message.
 */
@Serializable
data class SubmitReportRequest(
    val clientReportId: String,
    val target: String,
    val accountId: String? = null,
    val conversationId: String? = null,
    val messageId: String? = null,
    val reason: String,
    val details: String? = null
)

/** [alreadyReceived]: this person had already reported the same thing and it is still open; nothing new was stored. */
@Serializable
data class ReportReceipt(val reportId: String, val status: String, val alreadyReceived: Boolean = false)
