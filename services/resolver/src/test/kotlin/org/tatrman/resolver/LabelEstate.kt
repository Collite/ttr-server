// SPDX-License-Identifier: Apache-2.0
package org.tatrman.resolver

import com.google.protobuf.TextFormat
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import kotlinx.coroutines.runBlocking
import org.tatrman.fuzzy.api.GrpcService
import org.tatrman.fuzzy.config.AppConfig
import org.tatrman.fuzzy.core.Candidate
import org.tatrman.fuzzy.core.FuzzyMatcher
import org.tatrman.fuzzy.core.Lemmatizer
import org.tatrman.fuzzy.core.MatchVersion
import org.tatrman.fuzzy.core.NoopLemmatizer
import org.tatrman.fuzzy.core.RetrievalMode
import org.tatrman.fuzzy.core.StringRepository
import org.tatrman.fuzzy.core.WordForm
import org.tatrman.fuzzy.loader.LexiconArchiveSource
import org.tatrman.fuzzy.loader.LoaderSource
import org.tatrman.fuzzy.v1.BatchMatchRequest
import org.tatrman.fuzzy.v1.BatchMatchResponse
import org.tatrman.fuzzy.v1.FuzzyMatch
import org.tatrman.fuzzy.v1.FuzzyServiceGrpcKt
import org.tatrman.fuzzy.v1.FuzzyStatusRequest
import org.tatrman.fuzzy.v1.FuzzyStatusResponse
import org.tatrman.fuzzy.v1.LookupRequest
import org.tatrman.fuzzy.v1.LookupResponse
import org.tatrman.nlp.v1.AnalyzeRequest
import org.tatrman.nlp.v1.AnalyzeResponse
import org.tatrman.nlp.v1.Capability
import org.tatrman.nlp.v1.NlpOp
import org.tatrman.nlp.v1.StatusResponse
import org.tatrman.resolver.client.FuzzyClient
import org.tatrman.resolver.client.NlpClient
import org.tatrman.resolver.model.ResolverThresholds
import org.tatrman.resolver.pipeline.LookupRoundConfig
import org.tatrman.resolver.pipeline.LookupRounds
import org.tatrman.resolver.pipeline.ResolverPipeline
import org.tatrman.resolver.registry.LexiconArchiveRegistrySource
import org.tatrman.resolver.registry.SnapshotRegistry
import org.tatrman.resolver.token.ResumeTokenCodec
import org.tatrman.resolver.v1.FreshQuestion
import org.tatrman.resolver.v1.GateRequest
import org.tatrman.resolver.v1.Hypothesis
import org.tatrman.resolver.v1.HypothesisOutcome
import org.tatrman.resolver.v1.Span
import org.tatrman.resolver.v1.ResolutionState
import org.tatrman.resolver.v1.ResolveRequest
import org.tatrman.resolver.v1.ResolveResponse
import java.nio.file.Path
import java.nio.file.Paths

/**
 * The demo estate's compiled lexicon behind the real resolver pipeline and a real lex-matcher (v2, index-first), both
 * in this JVM. Only the analyser is a recording (`labels-in-case-forms/<key>.parse.txtpb`).
 *
 * **Provenance.**
 *  - `lexicon.tar.zst`: the lexicon of ttr-demo `84c37687`, sha256 `38c39cf0…`.
 *  - Parses: made offline, not recorded from a service. Lemma, tag and features are MorphoDiTa's
 *    (`czech-morfflex2.0-pdtc1.0-220710`) read by this repository's `pdt.py`; the tree is Stanza's (`cs`, 1.11.0);
 *    joined one token per span, as the nlp front's orchestrator does. No question holds a name or a date, and no NER ran.
 */
internal object LabelEstate : AutoCloseable {
    private val archive: Path = Paths.get(checkNotNull(javaClass.getResource("/$DIR/lexicon.tar.zst")).toURI())

    private val questions: Map<String, String> =
        resourceText("questions.txt").lines().filter { it.isNotBlank() }.associate {
            it.substringBefore('|') to it.substringAfter('|')
        }

    private val repository =
        StringRepository(
            AppConfig(serverPort = 0, grpcPort = 0, grpcReflectionEnabled = false, refreshIntervalSeconds = 0),
            object : LoaderSource {
                override suspend fun loadNextCache(): Map<String, List<Candidate>> = emptyMap()
            },
            lemmatizer = Words,
            snapshotSource = LexiconArchiveSource(archive),
        ).also { runBlocking { it.forceRefresh() } }

    /**
     * `words.tsv`, each word of the lexicon's labels read alone by the same MorphoDiTa: the word, its tokens' lemmas,
     * polarity, degree. The lemma axis of the matcher is left as it is without a lemmatiser.
     */
    private object Words : Lemmatizer {
        private val read: Map<String, WordForm> =
            resourceText("words.tsv").lines().filter { it.isNotBlank() }.associate { line ->
                val (word, lemma, polarity, degree) = line.split('\t')
                word to WordForm(word, lemma, polarity, degree)
            }

        override suspend fun lemmatize(tokens: Collection<String>): Map<String, String> =
            NoopLemmatizer.lemmatize(tokens)

        override suspend fun wordForms(words: Collection<String>): Map<String, WordForm> =
            words.mapNotNull { read[it] }.associateBy { it.word }
    }

    private val name = "label-estate-${System.nanoTime()}"
    private val server =
        InProcessServerBuilder
            .forName(name)
            .directExecutor()
            .addService(
                GrpcService(
                    FuzzyMatcher(repository, retrievalMode = RetrievalMode.INDEX_FIRST, matchVersion = MatchVersion.V2),
                    repository,
                ),
            ).build()
            .start()
    private val channel = InProcessChannelBuilder.forName(name).directExecutor().build()
    private val registry = SnapshotRegistry(LexiconArchiveRegistrySource(archive), ResolverThresholds.LIVE)

    /** What one question asked the matcher in its lookup rounds, in order. */
    class Asked {
        val lookups = mutableListOf<LookupRequest>()
    }

    private class Fuzzy(
        private val stub: FuzzyServiceGrpcKt.FuzzyServiceCoroutineStub,
        private val asked: Asked,
        private val learned: Map<String, FuzzyMatch>,
    ) : FuzzyClient {
        override suspend fun batchMatch(request: BatchMatchRequest): BatchMatchResponse {
            val response = stub.batchMatch(request).toBuilder()
            request.spansList.forEachIndexed { i, span ->
                if (span.categoriesCount == 0) learned[span.query]?.let { response.getResultsBuilder(i).addMatches(it) }
            }
            return response.build()
        }

        override suspend fun lookup(request: LookupRequest): LookupResponse {
            asked.lookups += request
            return stub.lookup(request)
        }

        override suspend fun getStatus(): FuzzyStatusResponse = stub.getStatus(FuzzyStatusRequest.getDefaultInstance())
    }

    private class Recorded(
        private val parse: AnalyzeResponse,
    ) : NlpClient {
        override suspend fun analyze(request: AnalyzeRequest): AnalyzeResponse = parse

        override suspend fun getStatus(): StatusResponse =
            StatusResponse
                .newBuilder()
                .setReady(true)
                .addCapabilities(Capability.newBuilder().setLanguage(parse.language).setOp(NlpOp.NER))
                .addCapabilities(Capability.newBuilder().setLanguage(parse.language).setOp(NlpOp.DEP_PARSE))
                .build()
    }

    fun parse(key: String): AnalyzeResponse =
        AnalyzeResponse
            .newBuilder()
            .also { TextFormat.getParser().merge(resourceText("$key.parse.txtpb"), it) }
            .build()

    fun resolve(
        key: String,
        asked: Asked = Asked(),
        parse: AnalyzeResponse = parse(key),
        learned: Map<String, FuzzyMatch> = emptyMap(),
    ): ResolveResponse = ask(questions.getValue(key), parse, asked, learned)

    /**
     * [text] resolved as the analyser's [parse] reads it. [learned] are rows the matcher has beside the lexicon, by
     * their word: names that somebody confirmed later, which the registry knows nothing of.
     */
    fun ask(
        text: String,
        parse: AnalyzeResponse,
        asked: Asked = Asked(),
        learned: Map<String, FuzzyMatch> = emptyMap(),
    ): ResolveResponse {
        parse.tokensList.forEach { t ->
            check(text.substring(t.charStart, t.charEnd) == t.text) { "offsets of '${t.text}' in '$text'" }
        }
        return runBlocking {
            pipeline(parse, asked, learned).resolve(
                ResolveRequest
                    .newBuilder()
                    .setConversationId("labels-in-case-forms")
                    .setFresh(FreshQuestion.newBuilder().setText(text).setLocale("cs"))
                    .build(),
            )
        }
    }

    private fun pipeline(
        parse: AnalyzeResponse,
        asked: Asked,
        learned: Map<String, FuzzyMatch>,
    ): ResolverPipeline {
        val fuzzy = Fuzzy(FuzzyServiceGrpcKt.FuzzyServiceCoroutineStub(channel), asked, learned)
        return ResolverPipeline(
            Recorded(parse),
            fuzzy,
            registry,
            emptyMap(),
            ResumeTokenCodec(mapOf("k1" to ByteArray(32) { it.toByte() }), activeKeyId = "k1"),
            // the rung as configured live, with a budget a cold test JVM cannot run out of
            lookupRounds = LookupRounds(fuzzy, LookupRoundConfig.DEFAULT.copy(budgetMs = 30_000)),
        )
    }

    /** [word] of the question [key] handed back to `resolve.gate`, as a caller does with a word that stayed open. */
    fun handBack(
        key: String,
        word: String,
        ref: String = "",
        correction: String = "",
    ): HypothesisOutcome {
        val state = resolve(key).resolutionState
        val at = questions.getValue(key).indexOf(word)
        val hypothesis =
            Hypothesis
                .newBuilder()
                .setSpan(
                    Span
                        .newBuilder()
                        .setStart(at)
                        .setEnd(at + word.length)
                        .setText(word),
                ).setRef(ref)
                .setCorrection(correction)
                .setProposingRung("local")
        val request =
            GateRequest
                .newBuilder()
                .setLattice(state)
                .addHypotheses(hypothesis)
                .build()
        return runBlocking { pipeline(parse(key), Asked(), emptyMap()).gate(request) }.outcomesList.single()
    }

    /** One line per mention (`M`), value (`V`) and gap (`G`): the words, then what they are bound to. */
    fun ResolutionState.lines(): List<String> =
        mentionsList.map { m ->
            "M ${m.span.text} → ${m.bindingsList.joinToString { it.ref }} " +
                m.frameRolesList.map { it.name.removePrefix("FRAME_ROLE_") }
        } +
            valuesList.map { v ->
                "V ${v.span.text} → " +
                    v.attributionsList.joinToString { if (it.hasBinding()) it.binding.ref else it.attributeRef }
            } +
            gapsList.map { "G ${it.span.text} ${it.kind.name.removePrefix("GAP_KIND_")}" }

    private fun resourceText(name: String): String =
        checkNotNull(javaClass.getResource("/$DIR/$name")) { "missing fixture $name" }.readText()

    private const val DIR = "labels-in-case-forms"

    override fun close() {
        channel.shutdownNow()
        server.shutdownNow()
        repository.close()
    }
}
