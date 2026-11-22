package com.cirava.app.features.planner

import com.cirava.app.testing.en
import com.cirava.app.domain.place.search.PlaceSearchError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the gathering-creation and venue-picker screens say (docs/adr/0046).
 *
 * The audit's third finding was that these screens did not exist at all, so this is the first test
 * that has ever asked what they tell a person. Two things matter more than the rest: that leaving a
 * venue out is presented as a choice rather than a mistake, and that a build with no place provider
 * says so instead of showing a search box that cannot answer.
 */
class PlannerVenueCopyTest {

    @Test
    fun `the blocker names one thing to fix, and the circle comes before the name`() {
        // A gathering belongs to a circle, so asking for a title first would be asking somebody to
        // fill in a form that cannot be submitted whatever they type.
        assertEquals("Choose a circle first — a gathering belongs to one.", PlannerVenueCopy.blocker(hasTitle = true, hasCircle = false)?.en())
        assertEquals("Give it a name, so everyone knows what it is.", PlannerVenueCopy.blocker(hasTitle = false, hasCircle = true)?.en())
        assertNull(PlannerVenueCopy.blocker(hasTitle = true, hasCircle = true)?.en())
    }

    @Test
    fun `a missing venue is described as valid, not as an error`() {
        // This is the sentence that stops somebody hunting for a venue they do not have. A gathering
        // without one is a real gathering; what it cannot do is offer directions.
        val text = PlannerVenueCopy.NO_VENUE.en()
        assertTrue(text, text.contains("works without one"))
        assertFalse(text, text.contains("required", ignoreCase = true))
        assertFalse(text, text.contains("must", ignoreCase = true))
    }

    @Test
    fun `the one consequence of adding a venue is stated at creation, not discovered later`() {
        assertTrue(PlannerVenueCopy.VENUE_EXPLAINS_NAVIGATE.en(), PlannerVenueCopy.VENUE_EXPLAINS_NAVIGATE.en().contains("Navigate"))
    }

    @Test
    fun `a build without a place provider says so and still names the two ways that work`() {
        val detail = PlannerVenueCopy.VENUE_SEARCH_UNAVAILABLE_DETAIL.en()
        assertTrue(detail, detail.contains("map"))
        assertTrue(detail, detail.contains("saved places"))
        // And never blames the person or their connection for a build-time decision.
        assertFalse(detail, detail.contains("offline", ignoreCase = true))
    }

    @Test
    fun `every search error has a sentence, and none of them is the error name`() {
        PlaceSearchError.entries.forEach { error ->
            val text = PlannerVenueCopy.venueSearchError(error).en()
            assertTrue("$error has no sentence", text.isNotBlank())
            assertFalse("$error was shown raw: $text", text.contains(error.name))
        }
    }

    @Test
    fun `being offline keeps the two things that still work, and does not pretend search will retry`() {
        val text = PlannerVenueCopy.venueSearchError(PlaceSearchError.NoNetwork).en()
        assertTrue(text, text.contains("offline"))
        assertTrue(text, text.contains("saved places"))
    }

    @Test
    fun `a quota or provider failure never names the provider or the quota`() {
        // The person did nothing, can do nothing about it, and the provider's name is not theirs to
        // be shown. Both say the same two usable things instead.
        listOf(PlaceSearchError.QuotaExceeded, PlaceSearchError.ProviderError).forEach { error ->
            val text = PlannerVenueCopy.venueSearchError(error).en()
            listOf("Google", "quota", "API", "key", "billing").forEach { forbidden ->
                assertFalse("$error leaked '$forbidden': $text", text.contains(forbidden, ignoreCase = true))
            }
        }
    }

    @Test
    fun `the point label is asked for rather than defaulted, and the copy says why in the asking`() {
        // "What should people call it?" rather than "Name (optional)": a venue label is what everyone
        // in the circle reads, and coordinates are not a place anybody recognises.
        val text = PlannerVenueCopy.VENUE_POINT_LABEL.en()
        assertTrue(text, text.contains("people"))
        assertFalse(text, text.contains("optional", ignoreCase = true))
    }

    @Test
    fun `the saved-places note states the privacy decision it would otherwise surprise somebody with`() {
        val text = PlannerVenueCopy.VENUE_SAVED_NOTE.en()
        assertTrue(text, text.contains("stay private"))
        assertTrue(text, text.contains("copies"))
    }

    @Test
    fun `no venue copy exposes an identifier, a coordinate or anything internal`() {
        val everything = listOf(
            PlannerVenueCopy.CREATE_TITLE.en(), PlannerVenueCopy.CREATE_TITLE_LABEL.en(), PlannerVenueCopy.CREATE_WHEN.en(),
            PlannerVenueCopy.CREATE_WHERE.en(), PlannerVenueCopy.CREATE_INVITE.en(), PlannerVenueCopy.CREATE_SAVE.en(),
            PlannerVenueCopy.ADD_VENUE.en(), PlannerVenueCopy.CHANGE_VENUE.en(), PlannerVenueCopy.NO_VENUE.en(),
            PlannerVenueCopy.VENUE_EXPLAINS_NAVIGATE.en(), PlannerVenueCopy.ALL_DAY.en(), PlannerVenueCopy.VENUE_TITLE.en(),
            PlannerVenueCopy.VENUE_USE.en(), PlannerVenueCopy.VENUE_SEARCH_LABEL.en(), PlannerVenueCopy.VENUE_SEARCH_HINT.en(),
            PlannerVenueCopy.VENUE_SEARCH_UNAVAILABLE.en(), PlannerVenueCopy.VENUE_SEARCH_UNAVAILABLE_DETAIL.en(),
            PlannerVenueCopy.VENUE_MAP_HINT.en(), PlannerVenueCopy.VENUE_OPEN_MAP.en(), PlannerVenueCopy.VENUE_POINT_LABEL.en(),
            PlannerVenueCopy.VENUE_NO_SAVED.en(), PlannerVenueCopy.VENUE_SAVED_NOTE.en()
        ) + PlaceSearchError.entries.map { PlannerVenueCopy.venueSearchError(it).en() } +
            listOfNotNull(PlannerVenueCopy.blocker(false, false)?.en(), PlannerVenueCopy.blocker(true, false)?.en())

        everything.forEach { text ->
            listOf("acct_", "g_", "c_", "place_", "ChIJ", "{", "}", "null").forEach { forbidden ->
                assertFalse("'$text' leaked '$forbidden'", text.contains(forbidden))
            }
            // A coordinate would be the worst of these: a venue's point is never read out as numbers.
            assertFalse("'$text' looks like a coordinate", Regex("""-?\d{1,3}\.\d{3,}""").containsMatchIn(text))
        }
        assertNotNull(PlannerVenueCopy.blocker(false, true)?.en())
    }
}
