// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docparser

/**
 * Configuration for the document handlers and paragraph splitter.
 * Callers pass it to the parser constructor.
 *
 * The default page limit is ten. The paragraph bounds are exercised by
 * the paragraph splitter tests.
 */
data class IngestionConfig(
    val splitterParagraphMinLen: Int = 30,
    val splitterParagraphMaxLen: Int = 200,
    val maxPdfPages: Int = 10,
) {
    companion object {
        val DEFAULT = IngestionConfig()
    }
}
