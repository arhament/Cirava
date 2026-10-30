package com.cirava.app.domain.identity

import com.cirava.app.core.design.component.initials
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonNamesTest {

    private val account = AccountId("32c08f1a-9dac-48ce-b9fc-18616b7fe12c")

    @Test
    fun aLabelWins_andABlankLabelDoesNot() {
        assertEquals("Ammi", PersonNames.of(account, "Ammi"))
        assertEquals("Member 32c08f", PersonNames.of(account, "  "))
        assertEquals("Member 32c08f", PersonNames.of(account, null))
    }

    @Test
    fun yourLabelWins_thenTheirChosenName_thenTheShortCode() {
        try {
            PersonNames.directory = mapOf(account to "Sana")
            assertEquals("Ammi", PersonNames.of(account, "Ammi"))
            assertEquals("Sana", PersonNames.of(account))
            PersonNames.directory = emptyMap()
            assertEquals("Member 32c08f", PersonNames.of(account))
        } finally {
            PersonNames.directory = emptyMap()
        }
    }

    @Test
    fun anUnnamedPerson_isRecognised_soTheAvatarShowsAGlyphNotFakeInitials() {
        assertTrue(PersonNames.isUnnamed(PersonNames.unnamed(account)))
        assertFalse(PersonNames.isUnnamed("Sana Malik"))
    }

    @Test
    fun initials_takeTwoWords_orTheFirstTwoCharactersOfOne() {
        assertEquals("SM", initials("Sana Malik"))
        assertEquals("AM", initials("ammi"))
        assertEquals("?", initials("   "))
    }
}
