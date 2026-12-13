// SPDX-License-Identifier: Apache-2.0
package org.tatrman.proto

import com.google.protobuf.DescriptorProtos.FileDescriptorProto
import java.io.File
import kotlin.system.exitProcess

// The breaking check against the last published tag (`just docs-check`).
//
// `ProtoCompatSpec` compares the protos with the COMMITTED baseline, and `just proto-baseline` moves that baseline
// in the same commit as a change: the in-build gate accepts a break the moment someone refreshes it. This check
// compares the protos with the baseline as it was committed at the newest published tag, so a break since the last
// release stays visible until it is accepted by a line in `compat/accepted-breaks.txt`:
//
//     <tag> | <the break, as breaksBetween prints it> | <flag id>
//
// A line that names another tag than the last one fails until it is removed: it accepted a break of a release
// that is no longer the reference.

/** One line of `compat/accepted-breaks.txt`. */
data class AcceptedBreak(
    val line: Int,
    val tag: String,
    val change: String,
    val flag: String,
)

/** What the check printed, and whether it failed. */
data class TagCheck(
    val report: List<String>,
    val failed: Boolean,
)

const val ACCEPTED_FORMAT = "<tag> | <the break, as the check prints it> | <flag id>"

/** The entries of an accepted-breaks file, and an error line for each line that is not one. */
fun parseAcceptedBreaks(text: String): Pair<List<AcceptedBreak>, List<String>> {
    val entries = mutableListOf<AcceptedBreak>()
    val errors = mutableListOf<String>()
    text.lines().forEachIndexed { index, raw ->
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
        val fields = line.split(" | ").map { it.trim() }
        if (fields.size != 3 || fields.any { it.isEmpty() }) {
            errors += "accepted-breaks.txt line ${index + 1} is not `$ACCEPTED_FORMAT`: $line"
        } else {
            entries += AcceptedBreak(index + 1, fields[0], fields[1], fields[2])
        }
    }
    return entries to errors
}

/**
 * Compares [current] with [tagBaseline], the baseline committed at [tag], and applies [accepted] (the text of
 * `compat/accepted-breaks.txt`). [tag] is null when no tag matching [pattern] is reachable from HEAD;
 * [tagBaseline] is null when the tag holds no baseline for [root]. Neither is a failure: there is nothing to compare.
 */
fun checkAgainstTag(
    root: String,
    pattern: String,
    tag: String?,
    tagBaseline: Map<String, FileDescriptorProto>?,
    current: Map<String, FileDescriptorProto>,
    accepted: String,
): TagCheck {
    val report = mutableListOf<String>()
    var failed = false
    val (entries, errors) = parseAcceptedBreaks(accepted)
    errors.forEach {
        report += "$root: $it"
        failed = true
    }
    for (entry in entries.filter { it.tag != tag }) {
        report +=
            "$root: accepted-breaks.txt line ${entry.line} names ${entry.tag}, but the last tag is " +
            "${tag ?: "none"}: remove the stale line"
        failed = true
    }
    when {
        tag == null ->
            report += "$root: no tag matching $pattern is reachable from HEAD; nothing to compare, the check passes"
        tagBaseline == null ->
            report += "$root: $tag holds no compat/wire-baseline.desc; nothing to compare, the check passes"
        else -> {
            val acceptedHere = entries.filter { it.tag == tag }.associateBy { it.change }
            val breaks = breaksBetween(tagBaseline, current)
            val open = breaks.filter { it !in acceptedHere }
            breaks.filter { it in acceptedHere }.forEach {
                report += "$root: accepted since $tag (${acceptedHere.getValue(it).flag}): $it"
            }
            open.forEach { report += "$root: breaking since $tag: $it" }
            if (open.isNotEmpty()) {
                failed = true
                report += "$root: to accept a break, add its line to $root/compat/accepted-breaks.txt:"
                open.forEach { report += "    $tag | $it | <flag id>" }
            } else if (breaks.isEmpty()) {
                report += "$root: no breaking change since $tag"
            }
        }
    }
    return TagCheck(report, failed)
}

/**
 * The `protoBreaks` Gradle task's entry. Arguments are `key=value`: `root`, `pattern`, `tag` (empty: none
 * reachable), `baseline` (the tag's baseline extracted to a file; empty: the tag holds none), `current` (the
 * descriptor set protoc just wrote), `accepted` (the accepted-breaks file; absent reads as empty).
 */
fun runProtoBreaks(
    args: Map<String, String>,
    print: (String) -> Unit,
): Int {
    val root = args["root"].orEmpty()
    val tag = args["tag"].orEmpty().ifEmpty { null }
    val baseline = args["baseline"].orEmpty().ifEmpty { null }?.let(::loadDescriptorSet)
    val accepted =
        args["accepted"]
            .orEmpty()
            .let { File(it) }
            .takeIf { it.isFile }
            ?.readText()
            .orEmpty()
    val check =
        checkAgainstTag(
            root = root,
            pattern = args["pattern"].orEmpty(),
            tag = tag,
            tagBaseline = baseline,
            current = loadDescriptorSet(args["current"]),
            accepted = accepted,
        )
    check.report.forEach(print)
    return if (check.failed) 1 else 0
}

fun main(args: Array<String>) {
    val parsed = args.associate { it.substringBefore("=") to it.substringAfter("=", "") }
    exitProcess(runProtoBreaks(parsed, ::println))
}
