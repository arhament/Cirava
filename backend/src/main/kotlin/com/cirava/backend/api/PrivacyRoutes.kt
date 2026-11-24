package com.cirava.backend.api

import com.cirava.backend.Backend
import com.cirava.backend.auth.actor
import com.cirava.backend.auth.authenticated
import com.cirava.contract.v1.AssistantLimits
import com.cirava.contract.v1.AutomationLimits
import com.cirava.contract.v1.CallLimits
import com.cirava.contract.v1.DrivingLimits
import com.cirava.contract.v1.MessagingLimits
import com.cirava.contract.v1.PrivacyLimits
import com.cirava.contract.v1.PrivacySectionDto
import com.cirava.contract.v1.PrivacySummaryResponse
import com.cirava.contract.v1.SafetyLimits
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import kotlinx.serialization.json.JsonObject
import java.time.Duration

/**
 * The person's data rights (docs/adr/0051): what is kept, and all of it as one download. Keyed by the
 * session's account only; no route here takes an account id.
 */
fun Route.privacyRoutes(backend: Backend) {
    val export = backend.dataExport
    val limiter = backend.rateLimiter
    val exportPolicy = RateLimitPolicy("account-export", PrivacyLimits.EXPORTS_PER_HOUR, Duration.ofHours(1))
    val readPolicy = RateLimitPolicy("account-privacy", 120, Duration.ofMinutes(10), failClosed = false)
    val bySubject: (ApplicationCall) -> String = { it.attributes[ActorKeyAttribute] }
    val historyDays = backend.config.location.history.retention.toDays()

    authenticated(backend.sessions) {
        route("/account") {
            rateLimited(limiter, exportPolicy, bySubject) {
                get("/export") {
                    val actor = call.actor.accountId
                    val document = export.export(actor)
                    val day = backend.clock.instant().toString().take(10)
                    call.response.header(
                        HttpHeaders.ContentDisposition,
                        ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, "cirava-data-$day.json").toString()
                    )
                    call.respondText(prettyJson.encodeToString(JsonObject.serializer(), document), ContentType.Application.Json)
                }
            }
            rateLimited(limiter, readPolicy, bySubject) {
                get("/privacy") {
                    val actor = call.actor.accountId
                    val counts = export.counts(actor)
                    val account = backend.accounts.get(actor)
                    call.respond(PrivacySummaryResponse(
                        sections = SHOWN.map { (key, title) -> PrivacySectionDto(key, title, counts[key] ?: 0, kept(key, historyDays)) },
                        deletionScheduledFor = account?.deletionScheduledFor,
                        serverTime = backend.clock.instant()
                    ))
                }
            }
        }
    }
}

/** The sections the privacy screen shows, in its order, with their titles. The export has all of them and a few more. */
private val SHOWN = listOf(
    "latestLocation" to "Your latest location",
    "locationHistory" to "Your location trail",
    "locationSharing" to "Location sharing you gave or received",
    "locationAccessLog" to "Record of who viewed your location",
    "messagesYouWrote" to "Messages you wrote",
    "calls" to "Calls",
    "trips" to "Trips",
    "safetySessions" to "Check-ins",
    "safetyAlerts" to "Safety alerts about you",
    "emergencyContacts" to "Your emergency contacts",
    "drivingSummaries" to "Driving summaries",
    "automations" to "Automations",
    "assistantToolCalls" to "Assistant activity record",
    "circles" to "Circles",
    "devices" to "Devices",
    "sessions" to "Sign-ins"
)

private fun kept(key: String, historyDays: Long): String = when (key) {
    "latestLocation" -> "Until you stop sharing, sign out, or delete it"
    "locationHistory" -> "$historyDays day${if (historyDays == 1L) "" else "s"}, or until you delete it"
    "locationAccessLog" -> "Until you delete your account"
    "messagesYouWrote" -> "Until deleted, or ${MessagingLimits.CLOSED_CONVERSATION_DAYS} days after the conversation closes"
    "calls" -> "${CallLimits.HISTORY_DAYS} days"
    "trips" -> "${com.cirava.contract.v1.TripLimits.COMPLETED_RETENTION_MINUTES} minutes after the trip ends"
    "safetySessions", "safetyAlerts" -> "${SafetyLimits.RETENTION_HOURS} hours after they end"
    "drivingSummaries" -> "${DrivingLimits.RETENTION_DAYS} days"
    "automations" -> "Until you delete them; their run record ${AutomationLimits.EXECUTION_RETENTION_DAYS} days"
    "assistantToolCalls" -> "${AssistantLimits.AUDIT_RETENTION_DAYS} days"
    "circles" -> "Until ${com.cirava.contract.v1.CircleLimits.DISSOLVED_RETENTION_DAYS} days after a circle is dissolved, or until you delete your account"
    else -> "Until you delete your account"
}

private val prettyJson = kotlinx.serialization.json.Json { prettyPrint = true }
