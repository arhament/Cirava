package com.cirava.contract.v1

import kotlinx.serialization.Serializable
import java.text.Normalizer

/**
 * Display names (docs/adr/0053). Optional; chosen by the person; shown only to people who share an
 * active circle with them. A private label someone gives you on their own phone still wins for them.
 */
@Serializable
data class ProfileResponse(val accountId: String, val displayName: String? = null)

@Serializable
data class UpdateProfileRequest(val displayName: String? = null)

/** The names of the people the caller may see now. Accounts without a name are left out. */
@Serializable
data class PeopleResponse(
    val people: List<PersonDto>,
    /** Who among the visible people has a photo, and its version (2026-11-29): fetch `/v1/people/{id}/photo` when it changes. */
    val photos: Map<String, Long> = emptyMap()
)

@Serializable
data class PersonDto(val accountId: String, val displayName: String)

object ProfileReasons {
    const val INVALID_NAME = "DisplayNameInvalid"
    const val INVALID_PHOTO = "PhotoInvalid"
}

object DisplayNames {
    const val MAX_LENGTH = 40

    /**
     * The one rule for a display name, shared by the phone (to say why before sending) and the server
     * (to decide). Trims, joins runs of spaces, normalizes to NFC, and refuses control characters,
     * direction overrides (which can make one name render as another) and anything over
     * [MAX_LENGTH]. Blank means "no name". Returns null for no name, or throws for a bad one.
     */
    fun normalize(raw: String?): String? {
        if (raw == null) return null
        val text = Normalizer.normalize(raw, Normalizer.Form.NFC).trim().replace(Regex("\\s+"), " ")
        if (text.isEmpty()) return null
        require(text.codePointCount(0, text.length) <= MAX_LENGTH) { "A name can be at most $MAX_LENGTH characters." }
        require(text.codePoints().noneMatch { Character.isISOControl(it) || it in BIDI_CONTROLS || Character.getType(it) == Character.FORMAT.toInt() }) {
            "A name can't contain hidden or control characters."
        }
        require(text.any { it.isLetterOrDigit() }) { "A name needs at least one letter or digit." }
        return text
    }

    private val BIDI_CONTROLS = (0x202A..0x202E) + (0x2066..0x2069) + listOf(0x200E, 0x200F, 0x061C)
}

/** Your photo was stored (2026-11-29); [version] is what `/v1/people` will list for you. */
@Serializable
data class PhotoResponse(val accountId: String, val version: Long)
