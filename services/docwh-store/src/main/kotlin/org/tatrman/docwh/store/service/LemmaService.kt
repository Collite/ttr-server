// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import org.tatrman.docwh.store.adapters.notebook.NotebookPort
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.clients.NlpClient
import org.tatrman.docwh.store.tx.Transactor
import java.time.Clock
import java.time.LocalDate
import kotlin.time.Duration

/** What a lemma backfill did: units lemmatized, units whose batch failed (left untouched), and its run. */
data class BackfillLemmasResult(
    val runId: String,
    val lemmatized: Int,
    val failed: Int,
    val skipped: Int,
)

/**
 * Czech lemmas for the units that have none: `POST /admin/backfillLemmas {notebookId?, limit,
 * unlabeledAs?, relemmatize?, runId?}`. It reads the worklist ([RelationalPort.unitsNeedingLemmas]), asks nlp's
 * `BatchLemmatize` per [BATCH] units ([backfillDeadline] each, plaintext in-cluster gRPC), and writes through the same
 * service method as `POST /load/lemmas` ([IngestionService.loadLemmas]) under the run `backfill-lemmas-<date>`, the
 * lemmatizer `nlp:<engine>@<version>` from nlp's answer. A failed batch leaves its units untouched and is counted, never
 * fatal.
 *
 * `relemmatize` redoes the units that already have lemmas too — lemmas written wrong (nlp's `BatchLemmatize` before
 * ttr-server#350 gave a text of several sentences another text's lemmas) or by an older lemmatizer. The worklist
 * leaves out the units its run already wrote, so repeated calls page through.
 *
 * The run is the caller's `runId`, else `backfill-lemmas-<date>` / `relemmatize-<date>`: a derived id
 * changes at midnight UTC, so a relemmatize paged across it would start over, and a second one on the same day would
 * find nothing to redo. Naming the run pages one redo across days; a new name redoes everything again.
 *
 * For a mart known to be Czech, the operator can set `unlabeledAs = "cs"` to treat units with no recorded language
 * as Czech. A v1 load records no language.
 */
class LemmaService(
    private val relational: RelationalPort,
    private val notebooks: NotebookPort,
    private val ingestion: IngestionService,
    private val transactor: Transactor,
    private val nlp: NlpClient?,
    private val backfillDeadline: Duration,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(LemmaService::class.java)

    suspend fun backfillLemmas(
        notebookId: String?,
        limit: Int,
        unlabeledAs: String?,
        relemmatize: Boolean = false,
        runId: String? = null,
    ): BackfillLemmasResult {
        val client =
            nlp ?: throw LoadRefusedException(409, "lemmas/nlp-unavailable", "docwh.store.nlp.grpc is not configured")
        if (limit !in 1..MAX_LIMIT) throw LoadRefusedException(400, "invalid limit", "1..$MAX_LIMIT")
        if (unlabeledAs != null && unlabeledAs != CZECH) {
            throw LoadRefusedException(
                400,
                "invalid unlabeledAs",
                "only \"$CZECH\": Czech units are indexed over lemmas",
            )
        }
        val run =
            runId?.trim()?.takeIf { it.isNotEmpty() }
                ?: "${if (relemmatize) "relemmatize" else "backfill-lemmas"}-${LocalDate.now(clock)}"
        val units =
            transactor.read {
                val sources =
                    notebookId?.let {
                        if (notebooks.get(it) == null) throw LoadRefusedException(404, "notebook_not_found", it)
                        notebooks.memberSourceIds(it)
                    }
                relational.unitsNeedingLemmas(
                    sources,
                    unlabeled = unlabeledAs != null,
                    limit = limit,
                    redoExceptRun = run.takeIf { relemmatize },
                )
            }
        var lemmatized = 0
        var failed = 0
        var skipped = 0
        for (batch in units.chunked(BATCH)) {
            try {
                val result = client.lemmatize(batch.map { it.contentText }, CZECH, backfillDeadline)
                val (updated, skippedNow) =
                    ingestion.loadLemmas(
                        run,
                        batch.mapIndexed {
                            i,
                            u,
                            ->
                            LemmaInput(u.id, result.lemmas[i].joinToString(" "), CZECH, result.lemmatizer)
                        },
                    )
                lemmatized += updated
                skipped += skippedNow
            } catch (e: LoadRefusedException) {
                throw e
            } catch (e: CancellationException) {
                throw e // a cancelled backfill is not a failed batch
            } catch (e: Exception) {
                log.warn("lemma backfill: a batch of {} units failed, left untouched: {}", batch.size, e.message)
                failed += batch.size
            }
        }
        return BackfillLemmasResult(run, lemmatized, failed, skipped)
    }

    companion object {
        const val BATCH = 64
        const val MAX_LIMIT = 10_000
        const val CZECH = "cs"
    }
}
