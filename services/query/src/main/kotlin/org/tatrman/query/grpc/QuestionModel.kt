// SPDX-License-Identifier: Apache-2.0
package org.tatrman.query.grpc

/**
 * The model of one try at a question. Translate names the model of each answer (`model_identity`), and all answers one
 * question uses must come from the same one. [saw] is called as an answer arrives, before anything in it is read: after
 * a change the next answer is often a refusal, and that refusal is not the question's.
 *
 * An answer without a name differs from one with a name. When none has a name (an older Translate), nothing is compared.
 */
internal class QuestionModel {
    /** The name every answer so far has; null before the first one. */
    var identity: String? = null
        private set

    /**
     * What validate called the model of its last look (`checked_model`), the one whose plan is dispatched; empty when
     * it named none. It is another kind of name than [identity], and is handed on as it is.
     */
    var checked: String = ""

    fun saw(next: String) {
        val first = identity
        if (first == null) {
            identity = next
        } else if (first != next) {
            throw ModelChangedException(first, next)
        }
    }
}

/** Two answers for one question came from different models. Nothing has been dispatched or sent to the caller. */
internal class ModelChangedException(
    val first: String,
    val next: String,
) : RuntimeException("the model changed from '$first' to '$next'", null, false, false)
