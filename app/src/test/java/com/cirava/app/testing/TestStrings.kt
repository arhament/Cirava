package com.cirava.app.testing

import com.cirava.app.R
import com.cirava.app.core.text.UiText
import java.io.File
import java.util.Locale

/**
 * Resolves [UiText] in JVM unit tests the way Android would for the default (English) resources:
 * `res/values/strings.xml` read directly, Android's escaping undone, English plural rules, and
 * `String.format` for arguments. So a copy test keeps asserting the exact sentence a person reads,
 * and also proves the resource exists and is escaped correctly.
 */
object TestStrings : UiText.Strings {

    private val file = File("src/main/res/values/strings.xml").takeIf { it.isFile } ?: File("app/src/main/res/values/strings.xml")
    private val xml by lazy { check(file.isFile) { "strings.xml not found: ${file.absolutePath}" }; file.readText() }

    private val strings: Map<String, Pair<String, Boolean>> by lazy {
        Regex("""<string name="([^"]+)"([^>]*)>([\s\S]*?)</string>""").findAll(xml)
            .associate { it.groupValues[1] to (decode(it.groupValues[3]) to it.groupValues[2].contains("formatted=\"false\"")) }
    }
    private val plurals: Map<String, Map<String, String>> by lazy {
        Regex("""<plurals name="([^"]+)"[^>]*>([\s\S]*?)</plurals>""").findAll(xml).associate { p ->
            p.groupValues[1] to Regex("""<item quantity="(\w+)">([\s\S]*?)</item>""").findAll(p.groupValues[2])
                .associate { it.groupValues[1] to decode(it.groupValues[2]) }
        }
    }
    private val stringNames: Map<Int, String> by lazy { namesOf(R.string::class.java) }
    private val pluralNames: Map<Int, String> by lazy { namesOf(R.plurals::class.java) }

    override fun string(id: Int, vararg args: Any): String {
        val name = stringNames[id] ?: error("No R.string field with id $id")
        val (value, unformatted) = strings[name] ?: error("R.string.$name is not in strings.xml")
        return if (args.isEmpty() || unformatted) value else String.format(Locale.US, value, *args)
    }

    override fun plural(id: Int, count: Int, vararg args: Any): String {
        val name = pluralNames[id] ?: error("No R.plurals field with id $id")
        val items = plurals[name] ?: error("R.plurals.$name is not in strings.xml")
        val form = if (count == 1) "one" else "other"
        val value = items[form] ?: items["other"] ?: error("R.plurals.$name has no '$form' or 'other' item")
        return if (args.isEmpty()) value else String.format(Locale.US, value, *args)
    }

    fun string(name: String): String = strings[name]?.first ?: error("R.string.$name is not in strings.xml")

    private fun namesOf(type: Class<*>): Map<Int, String> =
        type.fields.filter { it.type == Int::class.javaPrimitiveType }.associate { it.getInt(null) to it.name }

    /** Android's resource-string rules: outer quotes keep whitespace, backslash escapes, entities. */
    internal fun decode(raw: String): String {
        val sb = StringBuilder()
        var quoted = false
        var i = 0
        val s = raw.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
        while (i < s.length) {
            val c = s[i]
            when {
                c == '\\' && i + 1 < s.length -> {
                    sb.append(when (val n = s[i + 1]) { 'n' -> '\n'; 't' -> '\t'; 'u' -> { val code = s.substring(i + 2, i + 6).toInt(16); i += 4; code.toChar() }; else -> n })
                    i += 2; continue
                }
                c == '"' -> { quoted = !quoted; i++; continue }
                !quoted && c.isWhitespace() -> {
                    // Unquoted runs of whitespace collapse to one space, as aapt2 does.
                    if (sb.isEmpty() || !sb.last().isWhitespace()) sb.append(' ')
                    while (i < s.length && s[i].isWhitespace()) i++
                    continue
                }
                else -> sb.append(c)
            }
            i++
        }
        return if (raw.trimStart().startsWith("\"")) sb.toString() else sb.toString().trim()
    }
}

/** The English a person would read. */
fun UiText.en(): String = resolve(TestStrings)
