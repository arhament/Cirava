package com.cirava.contract.v1

import kotlinx.serialization.Serializable

/**
 * Terms of use (docs/legal/terms-of-use.md, approved by the owner 29 Nov 2026). A person accepts a version; without
 * the current one the server refuses new content (messages, names, photos, circle names, plans) with
 * [TermsReasons.TERMS_NOT_ACCEPTED], and never refuses reading, safety, location, reports, blocks, export, deletion,
 * sign-in or calls. The acceptance record is the version and the time, nothing about the phone.
 */
object TermsVersions {
    /** The version the app bundles and shows. The server's current version is the one it answers with. */
    const val CURRENT = "2026-11-29"
}

object TermsReasons {
    const val TERMS_NOT_ACCEPTED = "TermsNotAccepted"
    /** The version accepted is not the server's current one (the app is older than the terms). */
    const val TERMS_VERSION_UNKNOWN = "TermsVersionUnknown"
}

/** Public: what the current terms are and where to read them. */
@Serializable
data class TermsInfoResponse(val currentVersion: String, val publishedAt: String, val url: String)

/**
 * The person's own state. [acceptedVersion] and [acceptedAt] are their latest acceptance, if any; [required] says whether
 * this server refuses new content until [currentVersion] is accepted (false while enforcement is off).
 */
@Serializable
data class TermsStatusResponse(
    val currentVersion: String,
    val acceptedVersion: String? = null,
    val acceptedAt: String? = null,
    val upToDate: Boolean,
    val required: Boolean,
    val url: String
)

@Serializable
data class AcceptTermsRequest(val version: String)
