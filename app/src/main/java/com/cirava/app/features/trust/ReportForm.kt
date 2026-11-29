package com.cirava.app.features.trust

import com.cirava.app.R
import com.cirava.app.domain.identity.AccountId
import com.cirava.contract.v1.ReportLimits
import com.cirava.contract.v1.ReportReasons
import com.cirava.contract.v1.ReportTargets
import com.cirava.contract.v1.SubmitReportRequest
import java.util.UUID

/** Who or what is being reported, as the screen that offers "Report" knows it (2026-11-29). */
sealed interface ReportSubject {
    val account: AccountId
    val name: String

    /** A person, from their screen or a conversation: the person, or their photo or name. */
    data class Person(override val account: AccountId, override val name: String, val hasPhoto: Boolean, val hasName: Boolean) : ReportSubject

    /** One message, from the message's actions. [messageId] is the message's client id, as the server knows it. */
    data class Message(override val account: AccountId, override val name: String, val conversationId: String, val messageId: String, val preview: String) : ReportSubject
}

/** What exactly is reported. */
enum class ReportWhat(val target: String, val label: Int) {
    Person(ReportTargets.PERSON, R.string.report_what_person),
    Photo(ReportTargets.PROFILE_PHOTO, R.string.report_what_photo),
    Name(ReportTargets.DISPLAY_NAME, R.string.report_what_name),
    Message(ReportTargets.MESSAGE, R.string.report_what_message)
}

enum class ReportReason(val wire: String, val label: Int) {
    Harassment(ReportReasons.HARASSMENT, R.string.report_reason_harassment),
    Threats(ReportReasons.THREATS, R.string.report_reason_threats),
    Abusive(ReportReasons.ABUSIVE_CONTENT, R.string.report_reason_abusive),
    Spam(ReportReasons.SPAM, R.string.report_reason_spam),
    Impersonation(ReportReasons.IMPERSONATION, R.string.report_reason_impersonation),
    Photo(ReportReasons.INAPPROPRIATE_PHOTO, R.string.report_reason_photo),
    Safety(ReportReasons.SAFETY_CONCERN, R.string.report_reason_safety),
    Other(ReportReasons.OTHER, R.string.report_reason_other)
}

/**
 * The report being written: pure, so every rule is tested without a screen. The client id is fixed for the life of
 * the form, so sending again after a failure is the same report, never a second one.
 */
data class ReportForm(
    val subject: ReportSubject,
    val what: ReportWhat? = (subject as? ReportSubject.Message)?.let { ReportWhat.Message },
    val reason: ReportReason? = null,
    val details: String = "",
    val step: Step = Step.Choose,
    val clientId: String = UUID.randomUUID().toString()
) {
    enum class Step { Choose, Review, Sending, Sent, Failed }

    /** What may be chosen: a message is a message; a person is the person, or their photo or name when they have one. */
    val choices: List<ReportWhat> get() = when (subject) {
        is ReportSubject.Message -> listOf(ReportWhat.Message)
        is ReportSubject.Person -> listOfNotNull(ReportWhat.Person, ReportWhat.Photo.takeIf { subject.hasPhoto }, ReportWhat.Name.takeIf { subject.hasName })
    }

    /** Reasons that fit what is reported: a photo leads with the photo reason; only a photo offers it. */
    val reasons: List<ReportReason> get() = when (what) {
        ReportWhat.Photo -> listOf(ReportReason.Photo) + ReportReason.entries.filter { it != ReportReason.Photo }
        else -> ReportReason.entries.filter { it != ReportReason.Photo }
    }

    val detailsTooLong: Boolean get() = details.trim().length > ReportLimits.MAX_DETAILS
    val canReview: Boolean get() = what != null && reason != null && reason in reasons && !detailsTooLong

    fun choose(w: ReportWhat) = if (w in choices) copy(what = w, reason = reason?.takeIf { it in ReportForm(subject, w).reasons }) else this
    fun reason(r: ReportReason) = copy(reason = r)
    fun details(text: String) = copy(details = text)
    fun review() = if (canReview) copy(step = Step.Review) else this
    fun back() = if (step == Step.Review || step == Step.Failed) copy(step = Step.Choose) else this
    fun sending() = if (step == Step.Review || step == Step.Failed) copy(step = Step.Sending) else this
    fun sent() = copy(step = Step.Sent)
    fun failed() = copy(step = Step.Failed)

    fun request(): SubmitReportRequest {
        val w = requireNotNull(what); val r = requireNotNull(reason)
        val m = subject as? ReportSubject.Message
        return SubmitReportRequest(
            clientReportId = clientId,
            target = w.target,
            accountId = subject.account.value,
            conversationId = m?.conversationId,
            messageId = m?.messageId,
            reason = r.wire,
            details = details.trim().takeIf { it.isNotEmpty() }
        )
    }
}
