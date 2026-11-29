package com.cirava.app.features.trust

/**
 * The bundled terms of use (assets/legal/terms-of-use.md, the same file as docs/legal/terms-of-use.md) turned into
 * blocks a screen can show (2026-11-29). Only what that file uses: a title, `##` headings, paragraphs, `-` and `1.`
 * lists, `**bold**` and `[text](url)`. HTML comments (notes for the owner) are dropped. Pure, so it is tested.
 */
object TermsText {
    sealed interface Block {
        data class Title(val text: String) : Block
        data class Heading(val text: String) : Block
        data class Paragraph(val text: String) : Block
        data class Bullet(val text: String) : Block
        data class Numbered(val number: Int, val text: String) : Block
    }

    sealed interface Span {
        data class Plain(val text: String) : Span
        data class Bold(val text: String) : Span
        data class Link(val text: String, val url: String) : Span
    }

    private val numbered = Regex("""^(\d+)\.\s+(.*)$""")

    fun parse(markdown: String): List<Block> {
        val text = markdown.replace("\r\n", "\n").replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
        val blocks = mutableListOf<Block>()
        var current: StringBuilder? = null
        var make: ((String) -> Block)? = null
        fun flush() {
            val c = current ?: return
            make?.let { blocks += it(c.toString().trim()) }
            current = null; make = null
        }
        fun start(line: String, maker: (String) -> Block) { flush(); current = StringBuilder(line); make = maker }
        for (raw in text.split('\n')) {
            val line = raw.trim()
            when {
                line.isEmpty() -> flush()
                line.startsWith("## ") -> { flush(); blocks += Block.Heading(line.removePrefix("## ").trim()) }
                line.startsWith("# ") -> { flush(); blocks += Block.Title(line.removePrefix("# ").trim()) }
                line.startsWith("- ") -> start(line.removePrefix("- ")) { Block.Bullet(it) }
                numbered.matches(line) -> {
                    val m = numbered.find(line)!!
                    val n = m.groupValues[1].toInt()
                    start(m.groupValues[2]) { Block.Numbered(n, it) }
                }
                current != null -> current!!.append(' ').append(line)
                else -> start(line) { Block.Paragraph(it) }
            }
        }
        flush()
        return blocks
    }

    private val inline = Regex("""\*\*(.+?)\*\*|\[(.+?)]\((\S+?)\)""")

    fun spans(text: String): List<Span> {
        val out = mutableListOf<Span>()
        var at = 0
        for (m in inline.findAll(text)) {
            if (m.range.first > at) out += Span.Plain(text.substring(at, m.range.first))
            out += if (m.groupValues[1].isNotEmpty()) Span.Bold(m.groupValues[1]) else Span.Link(m.groupValues[2], m.groupValues[3])
            at = m.range.last + 1
        }
        if (at < text.length) out += Span.Plain(text.substring(at))
        return out
    }

    /** The version line the file states ("Version 2026-11-29"), so a test can hold the asset and the app to one version. */
    fun statedVersion(markdown: String): String? = Regex("""Version (\d{4}-\d{2}-\d{2})""").find(markdown)?.groupValues?.get(1)
}
