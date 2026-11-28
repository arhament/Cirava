package com.cirava.app.features.location

import com.cirava.app.testing.en
import com.cirava.app.domain.activity.ActivityCertainty
import com.cirava.app.domain.activity.ActivityKind
import com.cirava.app.domain.activity.ActivityReading
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

/**
 * What the app says about an automatic activity (docs/adr/0046). The rule, as everywhere else in this
 * product: the copy claims exactly what the model knows.
 */
class ActivityCopyTest {

    private val now = Instant.parse("2026-10-02T09:00:00Z")

    private fun reading(
        kind: ActivityKind,
        certainty: ActivityCertainty = ActivityCertainty.High,
        at: Instant = now
    ) = ActivityReading(kind, certainty, at)

    @Test
    fun `each activity has a short label, and Unknown has none at all`() {
        assertEquals("Driving", ActivityCopy.label(reading(ActivityKind.Driving))?.en())
        assertEquals("Walking", ActivityCopy.label(reading(ActivityKind.Walking))?.en())
        assertEquals("Stationary", ActivityCopy.label(reading(ActivityKind.Stationary))?.en())
        assertEquals("Cycling", ActivityCopy.label(reading(ActivityKind.Cycling, ActivityCertainty.Medium))?.en())
        // Null rather than a word, so the caller omits the line instead of printing a hedge.
        assertNull(ActivityCopy.label(reading(ActivityKind.Unknown, ActivityCertainty.Low))?.en())
        assertNull(ActivityCopy.label(null)?.en())
    }

    @Test
    fun `no activity is ever rendered as stationary`() {
        // The distinction the whole model protects. A tunnel, a flat battery and a closed app all
        // produce no reading, and "stationary" for any of them would be Cirava inventing a claim about
        // somebody's body from the absence of data.
        assertNull(ActivityCopy.label(null)?.en())
        assertTrue(ActivityCopy.NOT_KNOWN.en().contains("can't tell"))
        assertTrue(!ActivityCopy.NOT_KNOWN.en().contains("Stationary", ignoreCase = true))
    }

    @Test
    fun `a fresh reading is stated plainly, and an old one says when`() {
        assertEquals("Driving", ActivityCopy.labelAt(reading(ActivityKind.Driving), now)?.en())
        assertEquals("Driving", ActivityCopy.labelAt(reading(ActivityKind.Driving, at = now.minusSeconds(100)), now)?.en())
        // Past the window it says when rather than what. Knowing somebody was "driving" four minutes
        // ago is nearly worthless and reads as current, which is the whole reason for the window.
        val old = ActivityCopy.labelAt(reading(ActivityKind.Driving, at = now.minusSeconds(240)), now)?.en()
        assertNotNull(old)
        assertTrue(old!!, old.startsWith("Driving "))
        assertTrue(old, old.contains("ago"))
        // The age already says "ago" ("13 min ago"): it was printed twice, "Driving 13 min ago ago" (two phones, 2026-11-28).
        assertTrue(old, !old.contains("ago ago"))
    }

    @Test
    fun `a confident reading needs no hedge, and an unsure one says so`() {
        assertNull(ActivityCopy.certaintyNote(reading(ActivityKind.Driving, ActivityCertainty.High))?.en())
        assertEquals("Just one reading so far.", ActivityCopy.certaintyNote(reading(ActivityKind.Walking, ActivityCertainty.Low))?.en())
        assertEquals("Not certain yet.", ActivityCopy.certaintyNote(reading(ActivityKind.Driving, ActivityCertainty.Medium))?.en())
    }

    @Test
    fun `cycling explains why it can never be certain, rather than looking merely vague`() {
        val note = ActivityCopy.certaintyNote(reading(ActivityKind.Cycling, ActivityCertainty.Medium))?.en()
        assertNotNull(note)
        // "Probably cycling" with no reason reads as sloppiness. This is a specific, permanent limit of
        // deriving activity from speed alone, and saying so is the difference between the two.
        assertTrue(note!!, note.contains("brisk walk"))
        assertTrue(note, note.contains("doesn't claim to be sure"))
    }

    @Test
    fun `an unknown reading gets no hedge either, because there is no claim to qualify`() {
        assertNull(ActivityCopy.certaintyNote(reading(ActivityKind.Unknown, ActivityCertainty.Low))?.en())
        assertNull(ActivityCopy.certaintyNote(null)?.en())
    }

    @Test
    fun `no activity copy claims certainty the model forbids`() {
        // Cycling cannot be High at all, so there is no path to a confident cycling label. Asserted
        // here as well as in the domain because this is the layer a person reads.
        ActivityKind.entries.forEach { kind ->
            val certainties = when (kind) {
                ActivityKind.Unknown -> listOf(ActivityCertainty.Low)
                ActivityKind.Cycling -> listOf(ActivityCertainty.Low, ActivityCertainty.Medium)
                else -> ActivityCertainty.entries
            }
            certainties.forEach { c ->
                val r = ActivityReading(kind, c, now)
                val text = (ActivityCopy.label(r)?.en() ?: "") + " " + (ActivityCopy.certaintyNote(r)?.en() ?: "")
                assertTrue(
                    "'$kind/$c' claims certainty: $text",
                    !text.contains("definitely", ignoreCase = true) && !text.contains("confirmed", ignoreCase = true)
                )
            }
        }
    }

    @Test
    fun `labelAt tolerates a reading from the future without producing nonsense`() {
        // A phone's clock and the server's disagree by seconds, routinely, and a negative age must not
        // become "Driving -3s ago".
        val ahead = ActivityCopy.labelAt(reading(ActivityKind.Driving, at = now.plusSeconds(5)), now)?.en()
        assertEquals("Driving", ahead)
    }

    @Test
    fun `the duration helper survives a long age`() {
        val label = ActivityCopy.labelAt(reading(ActivityKind.Walking, at = now.minus(Duration.ofDays(2))), now)?.en()
        assertNotNull(label)
        assertTrue(label!!, label.contains("ago"))
    }
}
