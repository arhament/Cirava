package com.cirava.backend.assistant

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Member refs are the model's private names for people; they never reach the person (docs/adr/0055). */
class MemberRefsTest {
    @Test
    fun `member refs are removed and card refs kept`() {
        assertEquals(
            "Arham is currently the only member in this circle.",
            withoutMemberRefs("Arham ([m1]) is currently the only member in this circle.")
        )
        assertEquals("Ben and a circle member are here.", withoutMemberRefs("Ben [m2] and a circle member (m3) are here."))
        assertEquals("Ben was updated 4 minutes ago [c2].", withoutMemberRefs("Ben [m2] was updated 4 minutes ago [c2]."))
        assertEquals("Nothing is planned.", withoutMemberRefs("  Nothing is planned. "))
    }
}
