// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.manifest

/**
 * A pack that does not load: the rule it breaks as a [slug] (`manifest/schema`, `graph/cycle`, …),
 * the pack-relative [file] that breaks it (null when the rule is about the whole feed) and what is wrong. Nothing is
 * half-loaded: the boot keeps the process up with `/ready` = 503 and this refusal in the body and the log.
 */
class PackRefusedException(
    val slug: String,
    val file: String?,
    val detail: String,
) : RuntimeException(if (file == null) "$slug: $detail" else "$slug: $file: $detail")
