// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import java.nio.charset.StandardCharsets.UTF_8
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID

/**
 * The last thing that a page of a list has looked at. The newest is first in such a list, so what is made later is on
 * no page after it.
 */
data class PageCursor(
    val at: Instant,
    val id: UUID,
) {
    fun text(): String = Base64.getUrlEncoder().withoutPadding().encodeToString("$at $id".toByteArray(UTF_8))

    companion object {
        /** Null for a text that no page has given. */
        fun of(text: String): PageCursor? =
            runCatching {
                val (at, id) =
                    Base64
                        .getUrlDecoder()
                        .decode(text)
                        .toString(UTF_8)
                        .split(' ')
                PageCursor(Instant.parse(at), UUID.fromString(id)).takeIf {
                    // The database knows fewer years than the text can name.
                    it.text() == text && it.at.atOffset(ZoneOffset.UTC).year in 1..9999
                }
            }.getOrNull()
    }
}
