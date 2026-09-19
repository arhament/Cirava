package com.cirava.app.domain.circle

/**
 * The shape an invitation takes when it leaves the phone: a `cirava://join/<token>`
 * link the person hands to someone through whatever channel they trust. The token is
 * the whole secret (ADR 0006); the link adds nothing but a way to open the app.
 */
object InvitationLink {
    const val SCHEME = "cirava"
    const val HOST = "join"
    private val tokenShape = Regex("^[A-Za-z0-9_-]{16,256}$")

    fun build(token: InvitationToken): String = "$SCHEME://$HOST/${token.expose()}"

    /** A full link, a path fragment, or a bare token; null when none of them. */
    fun parse(text: String): InvitationToken? {
        val trimmed = text.trim()
        val candidate = when {
            trimmed.startsWith("$SCHEME://$HOST/") -> trimmed.removePrefix("$SCHEME://$HOST/")
            trimmed.contains("/join/") -> trimmed.substringAfterLast("/join/")
            else -> trimmed
        }.substringBefore('?').substringBefore('#').trimEnd('/')
        return candidate.takeIf { tokenShape.matches(it) }?.let(InvitationToken::fromExposed)
    }
}
