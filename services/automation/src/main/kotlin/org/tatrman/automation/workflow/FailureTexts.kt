// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import org.tatrman.automation.llm.LlmGateway
import org.tatrman.automation.runner.CONNECTION_UNMAPPED
import org.tatrman.automation.runner.IDENTITY_UNAVAILABLE
import org.tatrman.automation.runner.MESSAGE_TOO_LARGE
import org.tatrman.automation.runner.NO_MEMORY_FOR_ANSWER
import org.tatrman.automation.runner.OUT_OF_MEMORY as OUT_OF_MEMORY_CODE

/**
 * Whose text a failure has. Every failure says it: a text from outside has a code, and only a text that this service made of
 * its own words is [OWN], which no code from outside can be taken for.
 */
@JvmInline
value class FailureCode private constructor(
    /** As the ledger keeps it. */
    val value: String,
) {
    companion object {
        private val plain = Regex("[A-Za-z][A-Za-z0-9_-]{0,63}")

        /** The text is this service's own, and the caller reads it whole. */
        val OWN = FailureCode("(own text)")

        /** A [code] from outside; one that is missing or no plain word is not repeated. */
        fun of(code: String?) = FailureCode(code?.takeIf(plain::matches) ?: FailureTexts.STEP_BROKEN)

        /** What the ledger has beside an error. Without anything nobody knows whose text it is. */
        fun stored(value: String?) = if (value == OWN.value) OWN else of(value)
    }
}

/**
 * What the caller of a run reads of a failure that came from outside the service. The text of a door, a database or a store
 * can name a host or a schema, so it stays in the journal and in the protocol; a result, an effect and a workflow's own
 * values have the code and this service's sentence for it.
 */
object FailureTexts {
    /** An exception ended the step, and it has no code of its own. */
    const val STEP_BROKEN = "step-broken"

    /** The service's own text for a step in which its memory ran out. */
    const val OUT_OF_MEMORY = "the service ran out of memory while it performed the step"

    /** The staging store failed, or refused a set for another reason than its size. */
    const val STAGING_FAILED = "staging-failed"

    /** What the door says of a policy's refusal, which reaches it as this status. */
    const val DENIED = "PERMISSION_DENIED"

    /** An error of the target. The target's own code stands beside it. */
    const val TARGET_ERROR = "procedure_failed"
    const val STORAGE_UNMAPPED = "storage-unmapped"

    private const val POLICY = "the policy does not allow it"
    private const val WORKER = "no worker that can do this is ready"
    private const val MODEL = "the statement does not fit the model or the database"

    /** The reference page prints this table. */
    val sentences: Map<String, String> =
        sortedMapOf(
            STEP_BROKEN to "an unexpected error ended the step",
            STAGING_FAILED to "the answer could not be kept in the staging store",
            STORAGE_UNMAPPED to "it is not set up which storage this call goes to",
            CONNECTION_UNMAPPED to "it is not set up which database this call goes to",
            IDENTITY_UNAVAILABLE to "the identity provider could not be reached",
            "identity-refused" to "the identity provider gave no token",
            "identity-unmapped" to "the token of the run's identity names nobody",
            "identity-mismatch" to "the identity provider answered with another identity",
            "deadline-exceeded" to "no answer came in time",
            "invalid-result" to "the answer could not be read",
            DENIED to POLICY,
            "UNAUTHENTICATED" to "the call was not accepted without a valid identity",
            "UNAVAILABLE" to "the query service could not be reached",
            "DEADLINE_EXCEEDED" to "no answer came in time",
            "ABORTED" to "the call was broken off",
            "CANCELLED" to "the call was broken off",
            "RESOURCE_EXHAUSTED" to "the query service has no capacity left, or the answer is too large",
            MESSAGE_TOO_LARGE to "the request or its answer is larger than the services take in one message",
            OUT_OF_MEMORY_CODE to NO_MEMORY_FOR_ANSWER,
            LlmGateway.UNREACHABLE to "the LLM gateway gave no answer",
            LlmGateway.BUSY to "the LLM gateway has no capacity left",
            LlmGateway.REFUSED to "the LLM gateway refused the call",
            LlmGateway.NO_FIT to "the answer of the LLM does not have the form that the call asks for",
            "INTERNAL" to "the query service failed",
            "UNKNOWN" to "the query service failed",
            "query_failed" to "the query service failed and gave no reason",
            "query_unavailable" to "the query service had no memory left for it",
            "worker_stream_failed" to "the connection to the worker was lost",
            "no_worker_for_connection" to WORKER,
            "no_stateful_worker_available" to WORKER,
            "worker_execution_failed" to "the database raised an error",
            "translator_unavailable" to "the question could not be translated just now; it can be asked again",
            "translator_failed" to "the statement could not be translated",
            "translator_rejected" to "the statement could not be translated",
            // The translator's own codes for a mistake in the statement.
            "parse_failed" to "the statement could not be read as SQL",
            "validation_failed" to
                "the statement does not fit the model: a name in it is unknown there, or a type does not fit",
            "rel_conversion_failed" to
                "the statement fits the model, but an expression or a value in it could not be converted",
            "join_unconditioned" to "a join in the statement has no condition, and the model gives none",
            "parse_pipeline_failed" to "the statement could not be translated",
            "parameter_unknown" to "the statement has a parameter that was not given",
            "parameter_in_string_literal" to "a parameter stands inside a quoted text of the statement",
            "parameter_unbound" to "a parameter of the statement has no value",
            "unknown_world" to "the query service does not serve the world this call goes to",
            "validator_unavailable" to "the policy could not be asked",
            "role_source_unavailable" to "the roles of the identity could not be read",
            "metadata_unavailable" to "the model could not be read",
            "access_denied" to POLICY,
            "column_denied" to "the policy does not allow a column of it",
            "identity" to "the call named no identity",
            "unknown_table" to MODEL,
            "relation_undecided" to "a policy names a schema, and this relation's schema is decided later",
            "plan_part_unknown" to
                "the policy service does not know a part of the statement's plan, and a policy applies",
            "schema_mixed" to MODEL,
            "schema_ambiguous" to MODEL,
            "connection_not_supported" to "the worker does not serve this connection",
            TARGET_ERROR to "the database raised an error, and nothing of the call stayed",
            "no_procedure_worker" to WORKER,
            "procedure_not_started" to "the worker could not begin the call",
            "procedure_connection_missing" to "the call names no connection",
            "procedure_connection_mismatch" to "the call names another connection than its world has",
            "procedure_shape" to "the call or its answer does not fit the procedure",
            "procedure_plan_changed" to "the call was changed on its way, and was not made",
            "procedure_request_invalid" to "the call carried what a procedure call cannot have",
            "procedure_not_decided" to "the policy gave no decision on the call",
            "row_writes_principal" to "the run's identity may not write rows",
            "write_under_row_policy" to "rows cannot be written where a row policy holds",
            "connection_read_only" to "the connection of this storage takes no rows",
        )

    fun of(code: String?): String {
        val shown = FailureCode.of(code).value
        return "$shown: ${sentences[shown] ?: "the call failed with a code this service has no sentence for"}"
    }

    /** Of a step's [error]: the whole text only when it is this service's own. */
    fun read(
        error: String,
        code: FailureCode,
    ): String = if (code == FailureCode.OWN) error else of(code.value)
}
