// SPDX-License-Identifier: Apache-2.0
package org.tatrman.fuzzy.core

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.tatrman.fuzzy.config.AppConfig
import org.tatrman.fuzzy.loader.DeclaredValue
import org.tatrman.fuzzy.loader.DeclaredVocabulary
import org.tatrman.fuzzy.loader.DeclaredVocabularyEntry
import org.tatrman.fuzzy.loader.LoaderSource
import org.tatrman.fuzzy.loader.SnapshotVocabularySource

// Regression tests for ER declared/learned member parent-category copying in StringRepository:
//  1. Global index stays free of duplicates (one copy per candidate, no doubled top-N slots).
//  2. Only TargetClass.MEMBER rows are copied to the parent 4-segment attribute category.
//  3. Learned overlay TargetClass.MEMBER rows under 5-segment ER keys are also copied to parent.
class ErMemberParentCategoryTest :
    StringSpec({
        val attrCategory = "er.entity.employee.full_name"
        val memberKey = "$attrCategory.Jan Novák"
        val config =
            AppConfig(serverPort = 0, grpcPort = 0, grpcReflectionEnabled = false, refreshIntervalSeconds = 0)

        "ER value label is indexed once in global index and does not consume two top-N slots" {
            runBlocking {
                val memberLoader =
                    object : LoaderSource {
                        override suspend fun loadNextCache(): Map<String, List<Candidate>> =
                            mapOf(
                                attrCategory to
                                    listOf("Jan Novák", "Honza Novák ml.").map { name ->
                                        val toks = Candidate.tokenize(name)
                                        Candidate.withLemmas(
                                            id = name,
                                            value = name,
                                            surfaceTokens = toks,
                                            lemmaTokens = toks,
                                            source = SourceTag.MEMBER,
                                            matchMethod = "TOKENS",
                                            category = attrCategory,
                                        )
                                    },
                            )
                    }
                val vocabSource =
                    object : SnapshotVocabularySource {
                        override suspend fun fetch(): DeclaredVocabulary =
                            DeclaredVocabulary(
                                listOf(
                                    DeclaredVocabularyEntry(
                                        category = memberKey,
                                        targetRef = memberKey,
                                        values =
                                            listOf(
                                                DeclaredValue(
                                                    id = "lex:$memberKey:cs:honza novák",
                                                    value = "Honza Novák",
                                                    source = SourceTag.DECLARED,
                                                    matchMethod = "TOKENS",
                                                    targetClass = TargetClass.MEMBER,
                                                ),
                                                DeclaredValue(
                                                    id = "lex:$memberKey:cs:non-member-row",
                                                    value = "Zaměstnanec",
                                                    source = SourceTag.DECLARED,
                                                    matchMethod = "EXACT",
                                                    targetClass = TargetClass.MODEL_OBJECT,
                                                ),
                                            ),
                                    ),
                                ),
                            )

                        override fun hash(): String = "er-parent-dedupe-v1"
                    }

                val repo = StringRepository(config = config, loaderSource = memberLoader, snapshotSource = vocabSource)
                try {
                    repo.forceRefresh()

                    // Parent 4-segment category gets ONLY the TargetClass.MEMBER row, never MODEL_OBJECT.
                    val parentIds = repo.getCandidates(attrCategory).map { it.id }
                    parentIds shouldContain "lex:$memberKey:cs:honza novák"
                    parentIds shouldNotContain "lex:$memberKey:cs:non-member-row"

                    // 5-segment key keeps all its rows for ReGate callers.
                    repo.getCandidates(memberKey).map { it.id } shouldContain "lex:$memberKey:cs:honza novák"

                    // Global candidate list holds each candidate exactly once (no duplicate copy).
                    val globalCopies =
                        repo.getCandidates(null).count { it.id == "lex:$memberKey:cs:honza novák" }
                    globalCopies shouldBe 1

                    // Uncategorized lookup with limit=2 must not spend both slots on the same label.
                    val matcher =
                        FuzzyMatcher(
                            repository = repo,
                            retrievalMode = RetrievalMode.INDEX_FIRST,
                            matchVersion = MatchVersion.V2,
                        )
                    val top2 =
                        matcher.match(
                            "Honza Novák",
                            category = null,
                            algorithmType = AlgorithmType.TATRMAN,
                            limit = 2,
                        )
                    top2.size shouldBe 2
                    top2.map { it.candidateId }.distinct().size shouldBe 2
                } finally {
                    repo.close()
                }
            }
        }

        "learned overlay TargetClass.MEMBER row under 5-segment ER key is copied to parent and unique globally" {
            runBlocking {
                val learnedAlias =
                    Candidate(
                        id = "ovl:$memberKey:cs:jenda novák",
                        value = "Jenda Novák",
                        source = SourceTag.LEARNED,
                        targetRef = memberKey,
                        matchMethod = "EXACT",
                        targetClass = TargetClass.MEMBER,
                        category = memberKey,
                    )
                val overlayStore =
                    object : OverlayStore {
                        override fun hash(): String = "ovl-v1"

                        override fun version(): String = "1"

                        override suspend fun learned(): Map<String, List<Candidate>> =
                            mapOf(memberKey to listOf(learnedAlias))

                        override fun pinned(): OverlayStore = this

                        override suspend fun consult(request: OverlayRequest): OverlayVerdict = OverlayVerdict.EMPTY
                    }

                val repo =
                    StringRepository(
                        config = config,
                        loaderSource =
                            object : LoaderSource {
                                override suspend fun loadNextCache(): Map<String, List<Candidate>> = emptyMap()
                            },
                        overlayStore = overlayStore,
                    )
                try {
                    repo.forceRefresh()

                    repo.getCandidates(attrCategory).map { it.id } shouldContain learnedAlias.id
                    repo.getCandidates(memberKey).map { it.id } shouldContain learnedAlias.id
                    repo.getCandidates(null).count { it.id == learnedAlias.id } shouldBe 1
                } finally {
                    repo.close()
                }
            }
        }
    })
