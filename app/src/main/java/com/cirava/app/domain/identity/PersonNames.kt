package com.cirava.app.domain.identity

import androidx.compose.runtime.mutableStateOf

/**
 * How Cirava names a person (docs/adr/0053), the same on every screen: the private label *you* gave
 * them, else the display name *they* chose (which the server shows only to their circle-mates), else
 * a short form of their identifier — never a made-up name and never a full 36-character id.
 *
 * [directory] holds the display names the server says this person may see. It is snapshot state, so
 * a screen that names someone redraws when the names arrive. Memory only; cleared at sign-out.
 */
object PersonNames {
    private const val SHORT_ID = 6

    /**
     * The words before a short id ("Member 32c08f"), in the reader's language. [CiravaApplication]
     * sets it from `R.string.person_unnamed_prefix` at start-up and on every configuration change;
     * the English default serves code that runs without resources (JVM unit tests).
     */
    @Volatile
    var unnamedPrefix: String = "Member "

    private val directoryState = mutableStateOf<Map<AccountId, String>>(emptyMap())
    var directory: Map<AccountId, String>
        get() = directoryState.value
        set(value) { directoryState.value = value }

    fun unnamed(account: AccountId): String = unnamedPrefix + account.value.take(SHORT_ID)

    /** True for a name [unnamed] made: its letters are an id, not initials, so avatars show a glyph. */
    fun isUnnamed(name: String): Boolean = name.startsWith(unnamedPrefix)

    fun of(account: AccountId, label: String? = null): String =
        label?.takeIf { it.isNotBlank() } ?: directory[account]?.takeIf { it.isNotBlank() } ?: unnamed(account)
}
