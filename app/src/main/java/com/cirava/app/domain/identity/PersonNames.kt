package com.cirava.app.domain.identity

/**
 * How Cirava shows a person nobody has named. Accounts have no global display name — a
 * person's name is the reader's own label for them — so an unnamed person is shown by a
 * short form of their identifier, the same on the map and in messages, rather
 * than a made-up name or a full 36-character id.
 */
object PersonNames {
    private const val SHORT_ID = 6

    private const val PREFIX = "Member "

    fun unnamed(account: AccountId): String = PREFIX + account.value.take(SHORT_ID)

    /** True for a name [unnamed] made: its letters are an id, not initials, so avatars show a glyph. */
    fun isUnnamed(name: String): Boolean = name.startsWith(PREFIX)

    fun of(account: AccountId, label: String?): String = label?.takeIf { it.isNotBlank() } ?: unnamed(account)
}
