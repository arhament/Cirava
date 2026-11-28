package com.cirava.app.features.location

import com.cirava.app.domain.circle.CircleId
import com.cirava.app.domain.identity.AccountId
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** Sharing with everyone in a circle, or the people chosen: one grant each, a failure for one stops nobody else. */
class ShareWithManyTest {
    private val test = CircleId("c-test")
    private fun person(id: String) = Shareable(test, "Test", AccountId(id))

    @Test
    fun `one grant per person, in order, duplicates once`() = runTest {
        val asked = mutableListOf<String>()
        val r = shareEach(listOf(person("ali"), person("amna"), person("ali"))) { asked += it.account.value; true }
        assertEquals(listOf("ali", "amna"), asked)
        assertEquals(listOf("ali", "amna"), r.shared.map { it.account.value })
        assertEquals(emptyList<Shareable>(), r.failed)
    }

    @Test
    fun `a refusal for one person does not stop the others and is reported`() = runTest {
        val r = shareEach(listOf(person("ali"), person("amna"), person("ehsan"))) { it.account.value != "amna" }
        assertEquals(listOf("ali", "ehsan"), r.shared.map { it.account.value })
        assertEquals(listOf("amna"), r.failed.map { it.account.value })
    }

    @Test
    fun `the durations offered are 1 hour, 8 hours, 24 hours and until I stop`() {
        assertEquals(listOf(3600L, 28_800L, 86_400L, null), ShareDuration.entries.map { it.seconds })
    }
}
