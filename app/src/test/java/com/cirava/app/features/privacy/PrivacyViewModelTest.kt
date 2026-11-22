package com.cirava.app.features.privacy

import com.cirava.app.testing.en
import com.cirava.app.data.privacy.PrivacyGateway
import com.cirava.app.data.privacy.PrivacyResult
import com.cirava.contract.v1.PrivacySectionDto
import com.cirava.contract.v1.PrivacySummaryResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.util.Optional

/**
 * The privacy screen's state (docs/adr/0051): it shows only what the server answered, says a file was
 * saved only once it was written, and says nothing was deleted when the server could not be asked.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PrivacyViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    @Before fun main() = Dispatchers.setMain(dispatcher)
    @After fun reset() = Dispatchers.resetMain()

    private val summary = PrivacySummaryResponse(listOf(PrivacySectionDto("locationHistory", "Your location trail", 12, "1 day")), null, Instant.EPOCH)

    private class Fake(var summary: PrivacyResult<PrivacySummaryResponse>) : PrivacyGateway {
        var export: PrivacyResult<String> = PrivacyResult.Ok("""{"format":"cirava-export-1"}""")
        var delete: PrivacyResult<Unit> = PrivacyResult.Ok(Unit)
        var deletes = 0
        override suspend fun summary() = summary
        override suspend fun export() = export
        override suspend fun deleteLocationData(): PrivacyResult<Unit> { deletes++; return delete }
    }

    @Test
    fun `with no backend the screen says nothing is kept on a server`() {
        assertEquals(PrivacyState.NoBackend, PrivacyViewModel(Optional.empty()).state.value)
    }

    @Test
    fun `the summary is the server's answer, and an unreachable server is not an empty one`() = runTest(dispatcher) {
        val fake = Fake(PrivacyResult.Ok(summary))
        val vm = PrivacyViewModel(Optional.of(fake))
        vm.refresh(); advanceUntilIdle()
        assertEquals(PrivacyState.Content(summary), vm.state.value)
        fake.summary = PrivacyResult.Unreachable
        vm.refresh(); advanceUntilIdle()
        assertEquals(PrivacyState.Unreachable, vm.state.value)
    }

    @Test
    fun `a download is called saved only after it was written`() = runTest(dispatcher) {
        val vm = PrivacyViewModel(Optional.of(Fake(PrivacyResult.Ok(summary))))
        vm.refresh(); advanceUntilIdle()
        var written: String? = null
        vm.export { written = it }; advanceUntilIdle()
        assertEquals("""{"format":"cirava-export-1"}""", written)
        assertEquals("Your data was saved.", vm.message.value?.en())

        vm.export { error("disk full") }; advanceUntilIdle()
        assertTrue(vm.message.value!!.en().contains("couldn't be saved"))
        assertEquals(false, (vm.state.value as PrivacyState.Content).busy)
    }

    @Test
    fun `deleting the trail is reported as done only when the server did it`() = runTest(dispatcher) {
        val fake = Fake(PrivacyResult.Ok(summary))
        val vm = PrivacyViewModel(Optional.of(fake))
        vm.refresh(); advanceUntilIdle()
        fake.delete = PrivacyResult.Unreachable
        vm.deleteLocationData(); advanceUntilIdle()
        assertEquals("Cirava couldn't be reached, so nothing was deleted.", vm.message.value?.en())
        fake.delete = PrivacyResult.Ok(Unit)
        vm.deleteLocationData(); advanceUntilIdle()
        assertTrue(vm.message.value!!.en().startsWith("Your location trail and latest point were deleted"))
        assertEquals(2, fake.deletes)
    }
}
