package com.cirava.app.l10n

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * New user-facing text goes into res/values/strings.xml, not into Kotlin (docs/l10n/localization-plan.md).
 *
 * Fails on a plain string literal passed to a composable that shows text — Text("…"), ListRow("…"),
 * SectionHeader("…"), ScreenHeader(title = "…"), BackLink("…"), ActionPill(text = "…") — the call
 * sites infra/local/extract-strings.mjs moved. It does not yet cover text built with interpolation or
 * chosen in *Copy objects; infra/local/string-audit.mjs counts those, and the plan says where they go.
 */
class HardcodedStringGuardTest {
    private val sources = File("src/main/java").takeIf { it.isDirectory } ?: File("app/src/main/java")

    private val literal = "\"(?:[^\"\\\\$]|\\\\.)*[A-Za-z]{2}(?:[^\"\\\\$]|\\\\.)*\""
    private val sites = listOf(
        Regex("""\bText\(\s*(?:text\s*=\s*)?$literal"""),
        Regex("""\b(?:ListRow|SectionHeader|BackLink)\(\s*(?:title\s*=\s*|label\s*=\s*|text\s*=\s*)?$literal"""),
        Regex("""\bScreenHeader\(\s*title\s*=\s*$literal"""),
        Regex("""\bActionPill\(\s*text\s*=\s*$literal""")
    )

    @Test
    fun noComposableShowsAPlainStringLiteral() {
        assertTrue("source root not found: ${sources.absolutePath}", sources.isDirectory)
        val offenders = sources.walkTopDown().filter { it.extension == "kt" }.flatMap { file ->
            file.readLines().mapIndexedNotNull { i, line ->
                if (sites.any { it.containsMatchIn(line) }) "${file.relativeTo(sources)}:${i + 1}: ${line.trim()}" else null
            }
        }.toList()
        assertTrue(
            "User-facing text belongs in res/values/strings.xml (stringResource). Found ${offenders.size}:\n" + offenders.joinToString("\n"),
            offenders.isEmpty()
        )
    }
}
