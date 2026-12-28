// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

/** One place that keeps the process files of workflows. A process key stands for one file. */
fun interface HeldFiles {
    /** The file that is held under the process [key] of [workflow]; null when there is none. */
    fun under(
        workflow: String,
        key: String,
    ): ByteArray?

    companion object {
        /** Of the files [stored], the earliest first: the first under [key] that has the compiler's forms and its own key. */
        fun first(
            key: String,
            stored: Sequence<ByteArray>,
        ): ByteArray? =
            stored.firstOrNull { file ->
                try {
                    val text = file.decodeToString(throwOnInvalidSequence = true)
                    WorkflowFileCheck.keyOf(text) == key && WorkflowFileCheck.problem(text, "") == null
                } catch (_: CharacterCodingException) {
                    false
                }
            }

        /** What is wrong with [file] under [key], for which [held] is held. */
        internal fun problem(
            key: String,
            file: ByteArray,
            held: ByteArray?,
        ): String? = "the key $key is held with other content".takeUnless { held == null || held.contentEquals(file) }
    }
}

/** What is wrong with the process file of [piece]; null also when it has none. */
internal fun HeldFiles.problem(piece: LoadedPiece): String? {
    val key =
        piece.manifest.workflow
            ?.bpmn
            ?.processKey ?: return null
    val file = piece.bpmn ?: return null
    return HeldFiles.problem(key, file.encodeToByteArray(), under(piece.manifest.name, key))
}
