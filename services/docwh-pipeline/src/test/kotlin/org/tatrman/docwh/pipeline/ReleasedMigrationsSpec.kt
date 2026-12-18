// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import java.io.File
import java.security.MessageDigest

/**
 * Applied migrations never change. Every migration under `src/main/resources/db` must keep the bytes recorded in
 * `released-migrations.sha256`, because a database that already ran it holds Flyway's checksum of those bytes and
 * refuses a build that resolves another. A fix is a new version.
 */
class ReleasedMigrationsSpec :
    FunSpec({
        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        val recorded =
            File("src/test/resources/released-migrations.sha256")
                .readLines()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .associate { line ->
                    val (sum, path) = line.split(Regex("\\s+"), limit = 2)
                    path to sum
                }
        val onDisk =
            File("src/main/resources/db")
                .walkTopDown()
                .filter { it.isFile && it.name.endsWith(".sql") }
                .associate { it.invariantSeparatorsPath to sha256(it.readBytes()) }

        test("every released migration keeps the bytes existing databases applied") {
            val changed = recorded.filter { (path, sum) -> onDisk[path] != sum }.keys.sorted()
            withClue("changed or missing: $changed") { changed.shouldBeEmpty() }
        }

        test("every migration is recorded") {
            (onDisk.keys - recorded.keys).sorted().shouldBeEmpty()
        }
    })
