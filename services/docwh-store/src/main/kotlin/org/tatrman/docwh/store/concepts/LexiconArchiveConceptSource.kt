// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.concepts

import org.tatrman.docwh.store.corpus.ConceptStatus
import org.tatrman.ttr.lexicon.CompiledEntry
import org.tatrman.ttr.lexicon.CompiledLexicon
import org.tatrman.ttr.lexicon.LexiconArchive
import org.tatrman.ttr.lexicon.SourceTag
import org.tatrman.ttr.lexicon.TargetFacts
import org.tatrman.ttr.snapshot.SnapshotId
import org.tatrman.ttr.snapshot.SnapshotReadResult
import org.tatrman.ttr.snapshot.SnapshotReader
import java.nio.file.Files
import java.nio.file.Path

/**
 * The concept mirror's interim source reads the compiled v6 lexicon archive at the configured [path].
 * Mount the archive read-only. The reader uses `ttr-snapshot` and `ttr-lexicon` without a runtime compiler.
 *
 * What it carries, and what it does not:
 *  - every `targets` entry whose `objectKind` is `concept` is a concept; its qname is the ref (`cn.<Name>`), its
 *    kind the stereotype;
 *  - labels are the concept's entry forms, the first per language. The compiler writes a concept's entries from the
 *    estate's authored `def term … { for: cn.X }` units only — the cn model's own `label:` is not in the archive — so a
 *    concept with no term has no label, and the forms are NORMALIZED (`TermNormalizer`: NFC, whitespace collapsed,
 *    lowercased). Both until metadata serves the model's labels;
 *  - `IS_A` from `ofRef` for a phase (its bearer) and a role (its base kind) — a quality's `of:` is its bearer, but a
 *    quality is not one;
 *  - no `INVOLVES` and no candidates: the archive has neither (both arrive with the metadata source);
 *  - the snapshot id is the archive's content id (`SnapshotId`, `sha256:` over the file's bytes), so a refresh is
 *    a no-op until the file changes.
 */
class LexiconArchiveConceptSource(
    private val path: Path,
) : ConceptSource {
    override suspend fun snapshot(snapshotId: String?): ConceptSnapshot {
        val bytes =
            try {
                Files.readAllBytes(path)
            } catch (e: Exception) {
                throw ConceptSourceException("the lexicon archive at $path is unreadable: ${e.message}", e)
            }
        val id = SnapshotId.of(bytes)
        if (snapshotId != null && snapshotId != id) {
            throw ConceptSourceException("the lexicon archive at $path is snapshot $id, not $snapshotId")
        }
        val contents =
            when (val read = SnapshotReader.read(bytes)) {
                is SnapshotReadResult.Ok -> read.contents
                is SnapshotReadResult.Failure -> throw ConceptSourceException("$path: ${read.reason}")
            }
        if (contents.manifest.kind != LexiconArchive.KIND) {
            throw ConceptSourceException("$path is a '${contents.manifest.kind}' archive, not a lexicon")
        }
        val lexicon =
            try {
                CompiledLexicon.fromJson(
                    contents.docs[LexiconArchive.LEXICON]
                        ?: throw ConceptSourceException("$path has no ${LexiconArchive.LEXICON}"),
                )
            } catch (e: ConceptSourceException) {
                throw e
            } catch (e: Exception) {
                throw ConceptSourceException("$path: ${LexiconArchive.LEXICON} does not decode: ${e.message}", e)
            }
        val forms = lexicon.entries.groupBy { it.targetRef }
        val concepts =
            lexicon.targets
                .filterValues { it.objectKind == TargetFacts.CONCEPT }
                .toSortedMap()
                .map { (qname, facts) ->
                    SourcedConcept(
                        qname = qname,
                        kind = facts.stereotype ?: "",
                        labels = labelsOf(forms[qname].orEmpty()),
                        status = ConceptStatus.PROMOTED,
                        isA = listOfNotNull(facts.ofRef?.takeIf { facts.stereotype in IS_A_STEREOTYPES }),
                    )
                }
        return ConceptSnapshot(id, concepts)
    }

    private companion object {
        /** The stereotypes whose `of:` is a kind-of: a phase of its bearer, a role of its base kind. */
        val IS_A_STEREOTYPES = setOf("phase", "role")

        /** One form per language — the model's label (METADATA) first, then the authored rows, each in archive order. */
        fun labelsOf(entries: List<CompiledEntry>): Map<String, String> {
            val ordered = entries.sortedBy { if (it.sourceTag == SourceTag.METADATA) 0 else 1 }
            val labels = sortedMapOf<String, String>()
            ordered.forEach { e -> e.lang.split('|').forEach { lang -> labels.putIfAbsent(lang, e.termNormalized) } }
            return labels
        }
    }
}
