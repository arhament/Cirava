package com.cirava.app.features.trust

import com.cirava.app.data.trust.TermsDirectory
import com.cirava.app.data.trust.TermsGateway
import com.cirava.app.data.trust.TermsOutcome
import com.cirava.contract.v1.TermsStatusResponse
import com.cirava.contract.v1.TermsVersions
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The bundled terms of use (2026-11-29): the approved text, shown whole, at the version the server accepts. */
class TermsTextTest {
    private fun file(path: String): File = File(path).takeIf { it.isFile } ?: File("app/$path")
    private val asset = file("src/main/assets/legal/terms-of-use.md")
    private val approved = File("../docs/legal/terms-of-use.md").takeIf { it.isFile } ?: File("docs/legal/terms-of-use.md")

    @Test
    fun `the app bundles exactly the approved text, at the version the app accepts`() {
        assertTrue("asset missing: ${asset.absolutePath}", asset.isFile)
        assertTrue("approved text missing: ${approved.absolutePath}", approved.isFile)
        assertEquals("assets/legal/terms-of-use.md must be a copy of docs/legal/terms-of-use.md", approved.readText().replace("\r\n", "\n"), asset.readText().replace("\r\n", "\n"))
        assertEquals(TermsVersions.CURRENT, TermsText.statedVersion(asset.readText()))
    }

    @Test
    fun `every section of the approved text is shown and the owner's notes are not`() {
        val blocks = TermsText.parse(asset.readText())
        val headings = blocks.filterIsInstance<TermsText.Block.Heading>().map { it.text }
        assertEquals(19, headings.size)
        assertEquals("1. Who can use Cirava", headings.first())
        assertEquals("19. Contact and complaints", headings.last())
        assertTrue(blocks.first() is TermsText.Block.Title)
        val all = blocks.joinToString(" ") { it.toString() }
        assertFalse("the HTML comment is dropped", all.contains("NOT reviewed by a lawyer"))
        assertEquals("section 7's list", 9, blocks.filterIsInstance<TermsText.Block.Numbered>().size)
        assertTrue(all.contains("Cirava is not an emergency service."))
    }

    @Test
    fun `list items keep their wrapped lines and inline marks become spans`() {
        val blocks = TermsText.parse("## A\n\n1. One line\n   and more.\n2. Two\n\n- **Bold** and [a link](https://x.test/p).\n\nPlain\ncontinued.")
        assertEquals(TermsText.Block.Heading("A"), blocks[0])
        assertEquals(TermsText.Block.Numbered(1, "One line and more."), blocks[1])
        assertEquals(TermsText.Block.Numbered(2, "Two"), blocks[2])
        assertEquals(TermsText.Block.Paragraph("Plain continued."), blocks[4])
        val spans = TermsText.spans((blocks[3] as TermsText.Block.Bullet).text)
        assertEquals(
            listOf(TermsText.Span.Bold("Bold"), TermsText.Span.Plain(" and "), TermsText.Span.Link("a link", "https://x.test/p"), TermsText.Span.Plain(".")),
            spans
        )
    }

    private class FakeGateway(var current: TermsStatusResponse?) : TermsGateway {
        val accepted = mutableListOf<String>()
        override suspend fun status() = current
        override suspend fun accept(version: String): TermsOutcome {
            accepted += version
            return TermsOutcome.Accepted(current!!.copy(acceptedVersion = version, acceptedAt = "2026-11-29T12:00:00Z", upToDate = true, required = false).also { current = it })
        }
    }

    private fun pending() = TermsStatusResponse(TermsVersions.CURRENT, upToDate = false, required = false, url = "https://example.test/terms")

    @Test
    fun `the app asks once per launch, accepts its bundled version, and forgets at sign-out`() = runBlocking {
        val gateway = FakeGateway(pending())
        val terms = TermsDirectory(gateway)
        assertFalse("nothing known yet, nothing asked", terms.shouldAsk)
        terms.refresh()
        assertTrue(terms.shouldAsk)
        terms.markAsked()
        assertFalse("not again this launch", terms.shouldAsk)
        assertTrue(terms.accept() is TermsOutcome.Accepted)
        assertEquals(listOf(TermsVersions.CURRENT), gateway.accepted)
        assertTrue(terms.status.value!!.upToDate)
        terms.clear()
        gateway.current = pending()
        terms.refresh()
        assertTrue("a new sign-in asks again", terms.shouldAsk)
    }

    @Test
    fun `with no server nothing is asked`() = runBlocking {
        val terms = TermsDirectory(TermsGateway.None)
        terms.refresh()
        assertFalse(terms.shouldAsk)
        assertEquals(TermsOutcome.NoServer, terms.accept())
    }
}
