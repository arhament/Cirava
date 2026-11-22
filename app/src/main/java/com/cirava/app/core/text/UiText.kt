package com.cirava.app.core.text

import android.content.Context
import android.content.res.Resources
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext

/**
 * Words chosen in code but resolved in the reader's language (docs/l10n/localization-plan.md).
 *
 * The `*Copy` objects decide *which* sentence a screen says; Android resources decide *how* it is
 * said. A copy function returns one of these, never English, and the screen (or the notification
 * builder) resolves it against the current configuration. Arguments may themselves be [UiText], so
 * a sentence that embeds another ("Heading to %1$s · Running") is translated as a whole, and
 * resolved inside-out.
 *
 * Values compare by content, so view-model state that holds them keeps working with `==`.
 */
sealed interface UiText {

    fun resolve(strings: Strings): String

    /** Text that is not Cirava's to translate: a person's name, a circle's name, a server's message. */
    data class Raw(val value: String) : UiText {
        override fun resolve(strings: Strings): String = value
    }

    class Res(@StringRes val id: Int, vararg val args: Any) : UiText {
        override fun resolve(strings: Strings): String = strings.string(id, *resolveArgs(strings, args))
        override fun equals(other: Any?) = other is Res && other.id == id && other.args.contentDeepEquals(args)
        override fun hashCode() = 31 * id + args.contentDeepHashCode()
        override fun toString() = "UiText.Res($id, ${args.contentDeepToString()})"
    }

    /** A count in a sentence: the quantity picks the grammatical form, then [args] fill it (often the count itself). */
    class Plural(@PluralsRes val id: Int, val count: Int, vararg val args: Any) : UiText {
        override fun resolve(strings: Strings): String = strings.plural(id, count, *resolveArgs(strings, args))
        override fun equals(other: Any?) = other is Plural && other.id == id && other.count == count && other.args.contentDeepEquals(args)
        override fun hashCode() = 31 * (31 * id + count) + args.contentDeepHashCode()
        override fun toString() = "UiText.Plural($id, $count, ${args.contentDeepToString()})"
    }

    /** Pieces of a list joined by a translatable separator (" · " in English). */
    data class Join(val parts: List<UiText>, @StringRes val separator: Int) : UiText {
        override fun resolve(strings: Strings): String = parts.joinToString(strings.string(separator)) { it.resolve(strings) }
    }

    /** Where resolution happens: Android resources in the app, `strings.xml` read directly in unit tests. */
    interface Strings {
        fun string(@StringRes id: Int, vararg args: Any): String
        fun plural(@PluralsRes id: Int, count: Int, vararg args: Any): String
    }

    companion object {
        private fun resolveArgs(strings: Strings, args: Array<out Any>): Array<Any> =
            Array(args.size) { i -> args[i].let { if (it is UiText) it.resolve(strings) else it } }
    }
}

/** Android's own resources: the reader's locale, plural rules and number formatting. */
class ResourceStrings(private val resources: Resources) : UiText.Strings {
    override fun string(id: Int, vararg args: Any): String =
        if (args.isEmpty()) resources.getString(id) else resources.getString(id, *args)

    override fun plural(id: Int, count: Int, vararg args: Any): String =
        if (args.isEmpty()) resources.getQuantityString(id, count) else resources.getQuantityString(id, count, *args)
}

fun UiText.resolve(resources: Resources): String = resolve(ResourceStrings(resources))

fun UiText.resolve(context: Context): String = resolve(context.resources)

/** Resolved in composition; re-read when the configuration (and so the language) changes. */
@Composable
@ReadOnlyComposable
fun UiText.resolve(): String {
    LocalConfiguration.current
    return resolve(LocalContext.current.resources)
}

fun res(@StringRes id: Int, vararg args: Any): UiText = UiText.Res(id, *args)

fun plural(@PluralsRes id: Int, count: Int, vararg args: Any): UiText = UiText.Plural(id, count, *args)

fun String.raw(): UiText = UiText.Raw(this)
