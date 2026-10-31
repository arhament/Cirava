package com.cirava.app.l10n

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A resource that starts or ends with a space is joined to other text ("shared." + " You're…"), and
 * Android trims that space unless the value is quoted. Found on the phone (2026-10-31): the circle
 * screen read "No location is being shared.You're the only person here…".
 */
class StringResourceWhitespaceTest {
    private val strings = File("src/main/res/values/strings.xml").takeIf { it.isFile } ?: File("app/src/main/res/values/strings.xml")

    @Test
    fun noResourceDependsOnWhitespaceAndroidWouldTrim() {
        assertTrue("strings.xml not found: ${strings.absolutePath}", strings.isFile)
        val offenders = Regex("""<string name="([^"]+)"[^>]*>([^<]*)</string>""").findAll(strings.readText())
            .filter { m -> val v = m.groupValues[2]; (v.firstOrNull()?.isWhitespace() == true || v.lastOrNull()?.isWhitespace() == true) }
            .map { it.groupValues[1] }
            .toList()
        assertTrue("Quote these values (\" text \") so Android keeps their edge spaces: $offenders", offenders.isEmpty())
    }
}
