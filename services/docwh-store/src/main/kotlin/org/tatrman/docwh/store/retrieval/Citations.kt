// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.retrieval

/** Builds [Citation] values for Store retrieval responses. */
object Citations {
    /**
     * A chunk's citation: `docwh://{notebook}/{source}/{unit}#c{start}-{end}` — the chunk's first span in code points
     * of its unit's text (the form the cn candidate contract's `doc://…#c<start>-<end>` uses). The locator is
     * the section's place in its parent (`¶idx`).
     */
    fun citationFor(
        chunk: ResolvedChunk,
        sourceTitle: String,
        unitIdx: Int,
        notebookId: String,
    ): Citation {
        val span = chunk.span
        return Citation(
            sourceId = chunk.sourceId,
            unitId = chunk.unitId,
            pageId = null,
            title = sourceTitle,
            locator = "¶$unitIdx",
            sourceRef = "docwh://$notebookId/${chunk.sourceId}/${span.unitId}#c${span.start}-${span.end}",
        )
    }

    /** Citation onto a compiled wiki page (pages lead retrieval). */
    fun citationForPage(
        pageId: Long,
        title: String,
        notebookId: String,
    ): Citation =
        Citation(
            sourceId = 0,
            unitId = 0,
            pageId = pageId,
            title = title,
            locator = "page",
            sourceRef = "docwh://$notebookId/page/$pageId",
        )
}
