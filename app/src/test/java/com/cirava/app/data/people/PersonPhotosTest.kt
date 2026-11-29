package com.cirava.app.data.people

import com.cirava.contract.v1.PeopleResponse
import com.cirava.contract.v1.PersonDto
import com.cirava.contract.v1.ProfileResponse
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Profile photos on the phone (2026-11-29): exactly the photos the server lists, fetched once per version, dropped
 * when no longer listed, and gone at sign-out.
 */
class PersonPhotosTest {
    private class Gateway : PeopleGateway {
        var listed: Map<String, Long> = emptyMap()
        val fetched = mutableListOf<String>()
        override suspend fun people() = PeopleResult.Ok(PeopleResponse(listOf(PersonDto("ana", "Ana")), listed))
        override suspend fun profile() = PeopleResult.Ok(ProfileResponse("me", null))
        override suspend fun setDisplayName(name: String?) = PeopleResult.Ok(ProfileResponse("me", name))
        override suspend fun photo(accountId: String): PeopleResult<ByteArray> {
            fetched += accountId
            return PeopleResult.Ok(byteArrayOf(listed[accountId]!!.toByte()))
        }
    }

    @After fun clean() = PersonPhotos.clear()

    @Test
    fun `a photo is fetched once per version and dropped when no longer listed`() = runTest {
        val g = Gateway()
        val directory = PeopleDirectory(g)
        g.listed = mapOf("ana" to 1L, "ben" to 1L)
        directory.refresh()
        assertEquals(setOf("ana", "ben"), PersonPhotos.photos.value.keys)
        assertEquals(2, g.fetched.size)

        directory.refresh()
        assertEquals("an unchanged photo is not fetched again", 2, g.fetched.size)

        g.listed = mapOf("ana" to 2L) // Ana changed hers, Ben removed his (or left the circle)
        directory.refresh()
        assertEquals(setOf("ana"), PersonPhotos.photos.value.keys)
        assertArrayEquals(byteArrayOf(2), PersonPhotos.photos.value["ana"]!!.jpeg)
        assertEquals(listOf("ana", "ben", "ana"), g.fetched)

        directory.clear()
        assertTrue("signed out: no photo stays on the phone", PersonPhotos.photos.value.isEmpty())
    }

    @Test
    fun `a photo that cannot be fetched is left out, not shown stale`() = runTest {
        val g = object : PeopleGateway by Gateway() {
            override suspend fun people() = PeopleResult.Ok(PeopleResponse(emptyList(), mapOf("ana" to 1L)))
            override suspend fun photo(accountId: String): PeopleResult<ByteArray> = PeopleResult.Unreachable
        }
        PeopleDirectory(g).refresh()
        assertTrue(PersonPhotos.photos.value.isEmpty())
    }
}
