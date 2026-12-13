// SPDX-License-Identifier: Apache-2.0
package org.tatrman.proto

import com.google.protobuf.DescriptorProtos.FileDescriptorProto
import com.google.protobuf.DescriptorProtos.FileDescriptorSet
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Files

/**
 * The breaking check against the last published tag (`just docs-check`). The fixtures are `ProtoCompatSpec`'s: one
 * synthetic shipped file and its mutations.
 */
class ProtoTagCheckSpec :
    StringSpec({
        val tag = "server-libs/v0.14.0"
        val pattern = "server-libs/v*"
        val atTag = mapOf("t.proto" to shipped())
        val dropped = mapOf("t.proto" to shipped { it.dropField("label") })
        val removed = "t.proto: Thing.label (#2) was removed"

        fun check(
            accepted: String = "",
            tagName: String? = tag,
            tagBaseline: Map<String, FileDescriptorProto>? = atTag,
        ) = checkAgainstTag("shared/proto", pattern, tagName, tagBaseline, dropped, accepted)

        "a field removed since the tag is reported even when the committed baseline was refreshed" {
            // `just proto-baseline` after the removal: the committed baseline IS the current protos, so the
            // in-build gate is green ...
            val refreshed = dropped
            breaksBetween(refreshed, dropped).shouldBeEmpty()

            // ... and the tag's baseline still names the field.
            val result = check()
            result.failed shouldBe true
            result.report.joinToString("\n") shouldContain "breaking since $tag: $removed"
            result.report.joinToString("\n") shouldContain "    $tag | $removed | <flag id>"
        }

        "the same break with its line in accepted-breaks.txt passes" {
            val result = check(accepted = "# header\n\n$tag | $removed | KD-F1\n")
            result.failed shouldBe false
            result.report.single() shouldContain "accepted since $tag (KD-F1): $removed"
        }

        "a line naming an older tag fails with 'remove the stale line'" {
            val result = check(accepted = "server-libs/v0.13.0 | $removed | KD-F1\n")
            result.failed shouldBe true
            result.report.first() shouldContain "line 1 names server-libs/v0.13.0, but the last tag is $tag"
            result.report.first() shouldContain "remove the stale line"
        }

        "no tag reachable: the check says so and passes" {
            val result = check(tagName = null, tagBaseline = null)
            result.failed shouldBe false
            result.report.single() shouldContain "no tag matching $pattern is reachable from HEAD"
        }

        "a tag that holds no baseline for the root: the check says so and passes" {
            val result = check(tagBaseline = null)
            result.failed shouldBe false
            result.report.single() shouldContain "$tag holds no compat/wire-baseline.desc"
        }

        "a line that is not three fields fails and names the format" {
            val result = check(accepted = "$tag | $removed\n$tag | $removed | KD-F1\n")
            result.failed shouldBe true
            result.report.first() shouldContain "line 1 is not `$ACCEPTED_FORMAT`"
        }

        "no break since the tag: it says so" {
            val result = checkAgainstTag("shared/proto", pattern, tag, atTag, atTag, "")
            result.failed shouldBe false
            result.report.single() shouldContain "no breaking change since $tag"
        }

        "the task's entry reads the descriptor sets and the accepted file from disk" {
            val dir = Files.createTempDirectory("proto-breaks")
            val baseline = dir.resolve("baseline.desc").toFile()
            val current = dir.resolve("current.desc").toFile()
            val accepted = dir.resolve("accepted-breaks.txt").toFile()
            baseline.writeBytes(
                FileDescriptorSet
                    .newBuilder()
                    .addFile(shipped())
                    .build()
                    .toByteArray(),
            )
            current.writeBytes(
                FileDescriptorSet
                    .newBuilder()
                    .addFile(shipped { it.dropField("label") })
                    .build()
                    .toByteArray(),
            )
            val args =
                mapOf(
                    "root" to "shared/proto",
                    "pattern" to pattern,
                    "tag" to tag,
                    "baseline" to baseline.path,
                    "current" to current.path,
                    "accepted" to accepted.path,
                )
            val lines = mutableListOf<String>()
            runProtoBreaks(args) { lines += it } shouldBe 1
            lines.joinToString("\n") shouldContain removed

            accepted.writeText("$tag | $removed | KD-F1\n")
            runProtoBreaks(args) {} shouldBe 0
            runProtoBreaks(args + ("tag" to "") + ("baseline" to "")) {} shouldBe 1 // the line is now stale
            accepted.writeText("")
            runProtoBreaks(args + ("tag" to "") + ("baseline" to "")) {} shouldBe 0
        }
    })
