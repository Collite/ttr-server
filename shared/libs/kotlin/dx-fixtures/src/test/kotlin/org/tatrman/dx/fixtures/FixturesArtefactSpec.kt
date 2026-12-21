// SPDX-License-Identifier: Apache-2.0
package org.tatrman.dx.fixtures

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import java.io.File
import java.security.MessageDigest

/**
 * The artefact carries the fixture source whole: its index names every file of `shared/proto/fixtures/dx` and no other,
 * and each resource on the classpath has the bytes the index gives.
 */
class FixturesArtefactSpec :
    StringSpec({
        val source = File(requireNotNull(System.getProperty("dx.fixtures")))

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
                "%02x".format(it)
            }

        fun resource(path: String): ByteArray? =
            javaClass.getResourceAsStream("/dx-fixtures/$path")?.use { it.readBytes() }

        val index =
            requireNotNull(resource("INDEX.sha256")) { "dx-fixtures/INDEX.sha256 is not on the classpath" }
                .toString(Charsets.UTF_8)
                .lines()
                .filter { it.isNotEmpty() }
                .associate { line -> line.substringAfter("  ") to line.substringBefore("  ") }

        "the index names every file of the source and no other" {
            val files =
                source
                    .walkTopDown()
                    .filter { it.isFile }
                    .map { it.relativeTo(source).invariantSeparatorsPath }
                    .toSortedSet()
            index.keys.toSortedSet() shouldBe files
        }

        "every indexed resource is on the classpath with the indexed bytes" {
            val wrong =
                index.filter { (path, digest) ->
                    val bytes = resource(path)
                    bytes == null || sha256(bytes) != digest
                }
            wrong.keys.shouldBeEmpty()
        }

        "the index is the source's bytes" {
            index.size shouldNotBe 0
            index.filter { (path, digest) -> sha256(File(source, path).readBytes()) != digest }.keys.shouldBeEmpty()
        }
    })
