// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.kinds

import org.jsoup.nodes.Element
import org.tatrman.docparser.DocNode
import org.tatrman.docparser.DocNodeType
import org.tatrman.docparser.JsonSection
import java.text.Normalizer

/**
 * One section `split` makes: its [text] (NFC), [title], [sectionPath] (the heading titles
 * down to it), the PDF [page] it is (`sections: pages`), and the code-point offsets the structural, page and
 * table-aware chunkers read from `Unit.metadata` — [headings] (`"<lo>-<hi>:<level>"`), [pageBreaks] (where each page
 * after the first begins) and [tables] (`"<lo>-<hi>|<row start>,…"`), in docproc's spelling. [rawOffsets], when the
 * cutter knows them (JSON), is per code point of [text] the raw code point it came from (-1 for none).
 */
class SplitSection(
    val title: String?,
    val text: String,
    val sectionPath: List<String>,
    val page: Int? = null,
    val headings: List<String> = emptyList(),
    val pageBreaks: List<Int> = emptyList(),
    val tables: List<String> = emptyList(),
    val rawOffsets: IntArray? = null,
)

/**
 * The section-cut rules (`packs/hartland-mini/README.md` "How the sections are cut"), over the parser's
 * [DocNode] tree — the parsers are docwh-store's, unchanged (`doc-parser`):
 * - **`headings`** — every heading of any level opens a section titled with it; the text is the parser's blocks up to
 *   the next heading, joined by `\n\n`, the heading itself not in it. A heading with no blocks of its own makes no
 *   section and appears only in its children's `sectionPath`. Blocks before the first heading form a section titled
 *   with the document title (the parser's root title — none for plain text, which is one untitled section);
 * - **`pages`** — one section per PDF page (`page` 1-based); a document without pages falls back to `none`;
 * - **`none`** — one section = the document: every block and heading title in order, the headings and page starts
 *   recorded as offsets.
 *
 * HTML headings are siblings of their blocks in the parser's tree (their children are their own text); Markdown
 * headings nest their blocks. A bold-only paragraph the HTML parser takes for a heading (`Hx`) sits one level below
 * the heading before it.
 */
object SectionCutter {
    const val HEADINGS = "headings"
    const val PAGES = "pages"
    const val NONE = "none"
    val MODES = setOf(HEADINGS, PAGES, NONE)

    private sealed interface Event

    private class Heading(
        val level: Int?,
        val title: String,
    ) : Event

    private class Block(
        val text: String,
        val node: DocNode,
    ) : Event

    private class PageStart(
        val page: Int,
    ) : Event

    fun cut(
        root: DocNode,
        mode: String,
    ): List<SplitSection> {
        require(mode in MODES) { "sections: '$mode' is not ${MODES.joinToString(" | ")}" }
        val events = mutableListOf<Event>().also { flatten(root, it) }
        return when {
            mode == HEADINGS -> byHeadings(root.title, events)
            mode == PAGES && events.any { it is PageStart } -> byPages(events)
            else -> listOfNotNull(whole(root.title, events))
        }
    }

    /** JSON: the handler's sections, titled, each its own path; NFC (offsets kept only when NFC changed nothing). */
    fun ofJson(sections: List<JsonSection>): List<SplitSection> =
        sections.map { s ->
            val nfc = nfc(s.text)
            SplitSection(
                title = s.title?.let(::nfc),
                text = nfc,
                sectionPath = listOfNotNull(s.title?.takeIf { it.isNotBlank() }?.let(::nfc)),
                rawOffsets = s.rawOffsets.takeIf { nfc == s.text },
            )
        }

    private fun flatten(
        n: DocNode,
        out: MutableList<Event>,
    ) {
        for (c in n.children) {
            when (c.type) {
                in HEADING_TYPES -> {
                    out += Heading(HEADING_TYPES.indexOf(c.type) + 1, c.title.orEmpty())
                    // an HTML heading's children are its own text; a Markdown heading's are its section
                    if (c.theHtml == null) flatten(c, out)
                }
                DocNodeType.Hx -> {
                    out += Heading(null, c.title.orEmpty())
                    flatten(c, out)
                }
                DocNodeType.PAGE -> {
                    out += PageStart(c.parentIndex + 1)
                    flatten(c, out)
                }
                else ->
                    if (c.children.isNotEmpty()) {
                        flatten(c, out)
                    } else {
                        c.text
                            .trim()
                            .takeIf { it.isNotBlank() }
                            ?.let { out += Block(it, c) }
                    }
            }
        }
    }

    private fun byHeadings(
        docTitle: String?,
        events: List<Event>,
    ): List<SplitSection> {
        val out = mutableListOf<SplitSection>()
        val stack = ArrayDeque<Pair<Int, String>>()
        var title: String? = docTitle
        var path: List<String> = listOfNotNull(docTitle)
        var body = Body()

        fun flush() {
            if (body.blocks > 0) out += body.section(title, path)
            body = Body()
        }
        for (e in events) {
            when (e) {
                is Heading -> {
                    flush()
                    val level = e.level ?: ((stack.lastOrNull()?.first ?: 0) + 1)
                    while (stack.isNotEmpty() && stack.last().first >= level) stack.removeLast()
                    stack.addLast(level to e.title)
                    title = e.title
                    path = stack.map { it.second }
                }
                is Block -> body.add(e)
                is PageStart -> body.pageStart()
            }
        }
        flush()
        return out
    }

    private fun byPages(events: List<Event>): List<SplitSection> {
        val out = mutableListOf<SplitSection>()
        var page: Int? = null
        var body = Body()
        for (e in events) {
            when (e) {
                is PageStart -> {
                    page?.let { if (body.blocks > 0) out += body.section(null, emptyList(), it) }
                    page = e.page
                    body = Body()
                }
                is Block -> body.add(e)
                is Heading -> body.heading(e.title, e.level ?: 1)
            }
        }
        page?.let { if (body.blocks > 0) out += body.section(null, emptyList(), it) }
        return out
    }

    private fun whole(
        docTitle: String?,
        events: List<Event>,
    ): SplitSection? {
        val body = Body()
        var level = 0
        for (e in events) {
            when (e) {
                is Block -> body.add(e)
                is Heading -> {
                    level = e.level ?: (level + 1)
                    body.heading(e.title, level)
                }
                is PageStart -> body.pageStart()
            }
        }
        return if (body.blocks > 0) body.section(docTitle, listOfNotNull(docTitle)) else null
    }

    /** A section's text being built: blocks joined by `\n\n`, the offsets recorded in code points as they land. */
    private class Body {
        private val text = StringBuilder()
        private var codePoints = 0
        private val headings = mutableListOf<String>()
        private val pageBreaks = mutableListOf<Int>()
        private val tables = mutableListOf<String>()
        private var pendingBreak = false
        var blocks = 0
            private set

        private fun append(s: String): Int {
            if (codePoints > 0) {
                text.append("\n\n")
                codePoints += 2
            }
            val at = codePoints
            text.append(s)
            codePoints += s.codePointCount(0, s.length)
            return at
        }

        fun add(b: Block) {
            val nfcText = nfc(b.text)
            if (pendingBreak && codePoints > 0) pageBreaks += codePoints + 2
            pendingBreak = false
            val at = append(nfcText)
            blocks++
            (b.node.theHtml as? Element)?.takeIf { it.tagName().equals("table", true) }?.let { table ->
                tableOffsets(table, nfcText, at)?.let { tables += it }
            }
        }

        fun heading(
            title: String,
            level: Int,
        ) {
            val t = nfc(title.trim()).takeIf { it.isNotEmpty() } ?: return
            val at = append(t)
            headings += "$at-${at + t.codePointCount(0, t.length)}:$level"
        }

        fun pageStart() {
            pendingBreak = true
        }

        fun section(
            title: String?,
            path: List<String>,
            page: Int? = null,
        ) = SplitSection(
            title = title?.let(::nfc),
            text = text.toString(),
            sectionPath = path.map(::nfc),
            page = page,
            headings = headings.toList(),
            pageBreaks = pageBreaks.toList(),
            tables = tables.toList(),
        )
    }

    /**
     * A table block's extent and row starts: the parser flattens a table to one line (cells by a space, rows by two),
     * so each row's text is found in order from where the previous one ended. A row not found leaves the table out
     * of `tables` (the table-aware chunker then treats it as text) rather than writing wrong offsets.
     */
    private fun tableOffsets(
        table: Element,
        blockText: String,
        at: Int,
    ): String? {
        val rows =
            table
                .select("tr")
                .map {
                    nfc(
                        it
                            .text()
                            .replace(' ', ' ')
                            .replace(Regex("\\s+"), " ")
                            .trim(),
                    )
                }.filter { it.isNotEmpty() }
        if (rows.isEmpty()) return null
        var cursor = 0
        val starts = mutableListOf<Int>()
        for (r in rows) {
            val i = blockText.indexOf(r, cursor)
            if (i < 0) return null
            starts += at + blockText.codePointCount(0, i)
            cursor = i + r.length
        }
        if (starts.first() != at) return null
        return "$at-${at + blockText.codePointCount(0, blockText.length)}|${starts.joinToString(",")}"
    }

    private val HEADING_TYPES =
        listOf(
            DocNodeType.H1,
            DocNodeType.H2,
            DocNodeType.H3,
            DocNodeType.H4,
            DocNodeType.H5,
            DocNodeType.H6,
            DocNodeType.H7,
        )

    fun nfc(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFC)
}
