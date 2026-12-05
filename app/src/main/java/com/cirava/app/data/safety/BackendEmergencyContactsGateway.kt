package com.cirava.app.data.safety

import com.cirava.app.core.security.Secret
import com.cirava.app.data.identity.ApiResult
import com.cirava.app.data.identity.KtorIdentityApi
import com.cirava.app.data.identity.SessionAccess
import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.identity.AccountOutcome
import com.cirava.app.domain.safety.ContactAlert
import com.cirava.app.domain.safety.ContactList
import com.cirava.app.domain.safety.SafetyAlertId
import com.cirava.app.domain.safety.SafetyAlertReason
import com.cirava.contract.v1.ContactAlertsResponse
import com.cirava.contract.v1.SafetyAlertCauses
import com.cirava.contract.v1.SafetyAlertStates
import com.cirava.app.domain.safety.ContactsResult
import com.cirava.app.domain.safety.EmergencyContact
import com.cirava.app.domain.safety.EmergencyContactId
import com.cirava.app.domain.safety.EmergencyContactVerification
import com.cirava.app.domain.safety.EmergencyContactsGateway
import com.cirava.app.domain.safety.IncomingContactRequest
import com.cirava.contract.v1.AddEmergencyContactRequest
import com.cirava.contract.v1.AnswerEmergencyContactRequest
import com.cirava.contract.v1.EditEmergencyContactRequest
import com.cirava.contract.v1.EmergencyContactDto
import com.cirava.contract.v1.EmergencyContactResponse
import com.cirava.contract.v1.EmergencyContactsResponse
import com.cirava.contract.v1.IncomingContactRequestsResponse
import com.cirava.contract.v1.ReorderEmergencyContactsRequest
import com.cirava.contract.v1.WireHeaders
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

/**
 * `/v1/safety/contacts` and `/v1/safety/contact-requests` (recovery audit R5, R10).
 *
 * The routes behind this existed since `aff09b8`; nothing on the phone called them, so a person could
 * not add a single emergency contact from the app the feature was built for.
 *
 * Phone numbers and addresses travel in these bodies and nowhere else — never into a log line, an
 * exception message or a notification. A refusal is reported in the server's own words, which the
 * server already keeps free of internal detail.
 */
class BackendEmergencyContactsGateway(
    private val baseUrl: String,
    private val session: SessionAccess,
    private val client: HttpClient = KtorIdentityApi.defaultClient()
) : EmergencyContactsGateway {

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

    override suspend fun list(): ContactsResult<ContactList> =
        call(EmergencyContactsResponse.serializer(), { client.get(url("/v1/safety/contacts")) { bearer(it) } }) { it.toList() }

    override suspend fun add(id: EmergencyContactId, displayName: String, phone: String?, email: String?, account: AccountId?) =
        send(
            EmergencyContactResponse.serializer(), "/v1/safety/contacts",
            AddEmergencyContactRequest.serializer(), AddEmergencyContactRequest(id.value, displayName, phone, email, account?.value)
        ) { it.contact.toDomain() }

    // Edit sends every field: an empty string clears a channel on the server, absent leaves it alone,
    // and the screen always knows the whole intended state.
    override suspend fun edit(id: EmergencyContactId, displayName: String, phone: String?, email: String?) =
        send(
            EmergencyContactResponse.serializer(), "/v1/safety/contacts/${id.value}",
            EditEmergencyContactRequest.serializer(), EditEmergencyContactRequest(displayName, phone ?: "", email ?: "")
        ) { it.contact.toDomain() }

    override suspend fun remove(id: EmergencyContactId): ContactsResult<Unit> =
        call<Unit, Unit>(null, { client.delete(url("/v1/safety/contacts/${id.value}")) { bearer(it) } }) { }

    override suspend fun reorder(ordered: List<EmergencyContactId>) =
        send(
            EmergencyContactsResponse.serializer(), "/v1/safety/contacts/order",
            ReorderEmergencyContactsRequest.serializer(), ReorderEmergencyContactsRequest(ordered.map { it.value })
        ) { it.toList() }

    override suspend fun requestVerification(id: EmergencyContactId): ContactsResult<EmergencyContact> =
        call(EmergencyContactResponse.serializer(), { access ->
            client.post(url("/v1/safety/contacts/${id.value}/verify")) { bearer(access); contentType(ContentType.Application.Json); setBody("{}") }
        }) { it.contact.toDomain() }

    override suspend fun incomingRequests(): ContactsResult<List<IncomingContactRequest>> =
        call(IncomingContactRequestsResponse.serializer(), { client.get(url("/v1/safety/contact-requests")) { bearer(it) } }) { body ->
            body.requests.mapNotNull { r ->
                runCatching { IncomingContactRequest(EmergencyContactId(r.contactId), AccountId(r.ownerId), r.askedAt) }.getOrNull()
            }
        }

    override suspend fun answer(request: IncomingContactRequest, accept: Boolean): ContactsResult<Unit> =
        send(
            EmergencyContactResponse.serializer(), "/v1/safety/contacts/${request.contactId.value}/answer",
            AnswerEmergencyContactRequest.serializer(), AnswerEmergencyContactRequest(accept, request.owner.value)
        ) { }

    override suspend fun incomingAlerts(): ContactsResult<List<ContactAlert>> =
        call(ContactAlertsResponse.serializer(), { client.get(url("/v1/safety/contact-alerts")) { bearer(it) } }) { body ->
            body.alerts.mapNotNull { a ->
                // A cause this phone does not know is dropped, never shown as some other emergency.
                val reason = when (a.cause) {
                    SafetyAlertCauses.HELP_REQUESTED -> SafetyAlertReason.HelpRequested
                    SafetyAlertCauses.MISSED_CHECK_IN -> SafetyAlertReason.MissedCheckIn
                    SafetyAlertCauses.ROUTE_DEVIATION -> SafetyAlertReason.RouteDeviation
                    else -> return@mapNotNull null
                }
                runCatching {
                    ContactAlert(
                        alertId = SafetyAlertId(a.alertId),
                        subject = AccountId(a.subjectId),
                        reason = reason,
                        createdAt = a.createdAt,
                        resolved = a.state == SafetyAlertStates.RESOLVED
                    )
                }.getOrNull()
            }
        }

    // ---- mapping -----------------------------------------------------------------------------------

    private fun EmergencyContactsResponse.toList() = ContactList(
        contacts = contacts.mapNotNull { it.toDomainOrNull() },
        smsAvailable = smsAvailable,
        emailAvailable = emailAvailable,
        emailStopped = contacts.filter { it.emailStopped }.map { EmergencyContactId(it.contactId) }.toSet()
    )

    private fun EmergencyContactDto.toDomain(): EmergencyContact = toDomainOrNull() ?: throw IllegalStateException("Unreadable contact")

    /** A row this phone cannot make sense of is dropped, never shown half-formed. */
    private fun EmergencyContactDto.toDomainOrNull(): EmergencyContact? = runCatching {
        EmergencyContact(
            id = EmergencyContactId(contactId),
            // The owner is whoever is asking; the server never answers with anybody else's list.
            owner = AccountId(OWNER_IS_CALLER),
            account = accountId?.let(::AccountId),
            displayName = displayName,
            phone = phone,
            email = email,
            position = position,
            verification = EmergencyContactVerification.valueOf(verification),
            verifiedAt = verifiedAt,
            createdAt = createdAt,
            updatedAt = updatedAt
        )
    }.getOrNull()

    // ---- plumbing ----------------------------------------------------------------------------------

    private fun url(path: String) = baseUrl.trimEnd('/') + path

    private fun HttpRequestBuilder.bearer(access: Secret) {
        header(WireHeaders.AUTHORIZATION, "Bearer " + access.expose())
    }

    private suspend fun <B : Any, R, T> send(
        responseSerializer: KSerializer<R>,
        path: String,
        bodySerializer: KSerializer<B>,
        body: B,
        map: (R) -> T
    ): ContactsResult<T> = call(responseSerializer, { access ->
        client.post(url(path)) {
            bearer(access); contentType(ContentType.Application.Json)
            header(WireHeaders.IDEMPOTENCY_KEY, UUID.randomUUID().toString())
            setBody(json.encodeToString(bodySerializer, body))
        }
    }, map)

    private suspend fun <B, T> call(
        serializer: KSerializer<B>?,
        request: suspend (Secret) -> HttpResponse,
        map: (B) -> T
    ): ContactsResult<T> {
        val outcome = session.withAccess { access ->
            val response = try {
                request(access)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withAccess ApiResult.Unreachable(e)
            }
            val text = runCatching { response.bodyAsText() }.getOrDefault("")
            if (!response.status.isSuccess()) return@withAccess ApiResult.Ok(ContactsResult.Refused(refusal(text)))
            val mapped: ContactsResult<T> = try {
                @Suppress("UNCHECKED_CAST")
                ContactsResult.Ok(if (serializer == null) map(Unit as B) else map(json.decodeFromString(serializer, text)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ContactsResult.Refused("Cirava's answer could not be read. Try again.")
            }
            ApiResult.Ok(mapped)
        }
        return (outcome as? AccountOutcome.Ok)?.value ?: ContactsResult.Unreachable
    }

    /** The server's own message — written for people, free of internal detail — or a plain fallback. */
    private fun refusal(body: String): String = runCatching {
        val root = json.parseToJsonElement(body).jsonObject
        (root["error"]?.jsonObject?.get("message") ?: root["message"])?.jsonPrimitive?.contentOrNull
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: "That couldn't be done. Try again."

    private companion object {
        /** The domain requires an owner; on this wire it is always the signed-in caller. */
        const val OWNER_IS_CALLER = "me"
    }
}
