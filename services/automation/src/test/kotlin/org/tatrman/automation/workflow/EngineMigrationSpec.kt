// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.cibseven.bpm.engine.ProcessEngine
import java.io.File

/** The engine's tables are created by our migration from its own scripts. An upgrade that changes them fails here. */
class EngineMigrationSpec :
    StringSpec({
        "V19 holds the library's create scripts, unchanged" {
            val migration = File("src/main/resources/db/migration/V19__workflow_engine.sql").readText()
            for (part in listOf("engine", "history", "identity")) {
                val path = "/org/cibseven/bpm/engine/db/create/activiti.postgres.create.$part.sql"
                val script = checkNotNull(ProcessEngine::class.java.getResource(path)) { "no $path" }.readText()
                (part to migration.contains(script.trimEnd())) shouldBe (part to true)
            }
        }
    })
