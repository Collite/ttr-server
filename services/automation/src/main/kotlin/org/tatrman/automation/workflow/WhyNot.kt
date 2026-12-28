// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.JsonObject
import org.tatrman.automation.bundle.Bundle
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource

class WhyNot(
    private val db: DataSource,
    private val bundle: (String) -> Bundle?,
    private val decisions: Decisions,
    private val timeout: Duration,
) {
    fun of(
        run: UUID,
        path: String,
        key: String,
    ): JsonObject = TODO("$db $bundle $decisions $timeout $run $path $key")
}
