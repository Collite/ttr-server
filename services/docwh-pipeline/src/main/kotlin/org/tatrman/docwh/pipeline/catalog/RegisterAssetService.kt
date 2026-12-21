// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.catalog

import io.grpc.Status
import org.slf4j.LoggerFactory
import org.tatrman.docwh.pipeline.dispatch.WarehouseReadiness
import org.tatrman.docwh.pipeline.dispatch.WorkItemDispatcher
import org.tatrman.docwh.pipeline.manifest.PackState
import org.tatrman.docwh.pipeline.plan.Planner
import org.tatrman.docwh.pipeline.stage.UnavailableStage
import org.tatrman.docwh.pipeline.state.ProcessingState
import org.tatrman.docwh.pipeline.v1.Asset
import org.tatrman.docwh.pipeline.v1.RegisterAssetRequest
import org.tatrman.docwh.pipeline.v1.SourceDocument
import org.tatrman.docwh.store.v1.Annotation
import org.tatrman.common.v1.ResponseMessage
import org.tatrman.common.v1.Severity
import java.security.MessageDigest
import java.time.Instant

/** A refused registration: its slug, the gRPC status it maps to (REST: the HTTP status) and the reason. */
class AssetRefusedException(
    val slug: String,
    val status: Status.Code,
    detail: String,
) : RuntimeException("$slug: $detail")

/** Stages bytes in SeaweedFS `docwh-stage` and reads back an already-staged key. */
interface AssetStage {
    fun put(
        sourceFeed: String,
        assetId: String,
        originalName: String,
        mimeType: String,
        content: ByteArray,
    ): String

    /** The bytes at [assetRef], or null when there is no such key. */
    fun find(assetRef: String): ByteArray?
}

/**
 * `RegisterAsset` v2 — the only connector entry, behind the gRPC
 * method and the REST mirror alike. The rules, each refused with its slug:
 * - `asset/no-pack` (FAILED_PRECONDITION) — no pack is loaded, or it was refused: there is no graph to plan;
 *   `asset/stage-unavailable` (UNAVAILABLE) — the stage has no S3 client ([UnavailableStage]), so no
 *   processing loop runs either: the stage's reason, not the next rule's;
 *   `asset/no-pipeline-db` — no `pipeline` DB to plan in (`docwh.pipeline.pipeline.db.url` unset);
 * - `asset/document-required` — `document.document_id` and `document.version` are required;
 * - `asset/unknown-feed` — `document.feed` is not a feed of the loaded pack;
 * - `asset/marts` — the document names exactly one mart in `context.marts` (the warehouse loads a source into one);
 * - `plan/unplannable` — the feed's graph needs what this release cannot plan ([Planner.unplannable]);
 * - `asset/content` — exactly one of `content` and `content_ref`; `asset/content-ref-missing` — the key is not in
 *   `docwh-stage`;
 * - `asset/bundle-invalid` — an initial-bundle annotation without the producer `import:<connector>@<version>`, or of
 *   a type that is not `Import.*`/`Section` in the registry, or with a span that is not `{unit_id: -1, start < end}`;
 * - `asset/version-conflict` (ALREADY_EXISTS) — this `(document_id, version)` was registered with other bytes.
 *
 * The same `(document_id, version)` with the same bytes answers the existing [Asset] — idempotent, no second plan
 * (and a registration whose plan was lost with the disposable `pipeline` DB is planned again) — with an
 * `asset/existing` INFO in its `messages`. A new version is a new asset and a new plan; the old plan is untouched.
 * Order: the catalogue first (the durable truth), then the plan and the split's work item in one `pipeline`
 * transaction. While [warehouse] says the warehouse lacks the pack's types, a feed with families producing them
 * answers an `asset/registry-pending` WARNING: those steps are held until it has them. While it lacks the pack's marts,
 * every feed answers an `asset/marts-pending` WARNING: its split is held until they are synced.
 */
class RegisterAssetService(
    private val pack: PackState,
    private val catalog: AssetCatalog,
    private val stage: AssetStage,
    private val state: ProcessingState?,
    private val planner: Planner?,
    private val dispatcher: WorkItemDispatcher?,
    private val warehouse: WarehouseReadiness = WarehouseReadiness.READY,
) {
    private val log = LoggerFactory.getLogger(RegisterAssetService::class.java)

    fun register(req: RegisterAssetRequest): Asset {
        val loaded =
            (pack as? PackState.Loaded)?.pack
                ?: throw AssetRefusedException(
                    "asset/no-pack",
                    Status.Code.FAILED_PRECONDITION,
                    "no pack is loaded: RegisterAsset plans a feed's graph",
                )
        if (loaded.frozenRegistration?.let { it != req } == true) {
            throw AssetRefusedException(
                "asset/frozen-registration",
                Status.Code.INVALID_ARGUMENT,
                "this pack accepts only its exact frozen registration",
            )
        }
        (stage as? UnavailableStage)?.let {
            throw AssetRefusedException(UnavailableStage.SLUG, Status.Code.UNAVAILABLE, it.reason)
        }
        if (state == null || planner == null) {
            throw AssetRefusedException(
                "asset/no-pipeline-db",
                Status.Code.FAILED_PRECONDITION,
                "no pipeline DB to plan in (docwh.pipeline.pipeline.db.url is not set)",
            )
        }
        val d = req.document
        if (!req.hasDocument() || d.documentId.isBlank() || d.version.isBlank()) {
            throw AssetRefusedException(
                "asset/document-required",
                Status.Code.INVALID_ARGUMENT,
                "document.document_id and document.version are required",
            )
        }
        val graph =
            loaded.feeds[d.feed]
                ?: throw AssetRefusedException(
                    "asset/unknown-feed",
                    Status.Code.INVALID_ARGUMENT,
                    "feed '${d.feed}' is not a feed of pack ${loaded.name} (${loaded.feeds.keys.joinToString()})",
                )
        if (d.context.martsCount != 1) {
            throw AssetRefusedException(
                "asset/marts",
                Status.Code.INVALID_ARGUMENT,
                "context.marts names ${d.context.martsList}: a document is loaded into exactly one mart",
            )
        }
        planner
            .unplannable(
                graph,
            )?.let { throw AssetRefusedException("plan/unplannable", Status.Code.FAILED_PRECONDITION, it) }
        checkBundle(req.initialBundleList, loaded.registry)
        // a withdrawn document takes no version again, these bytes or others: before anything is staged or planned
        catalog.withdrawal(d.documentId)?.let { w ->
            throw AssetRefusedException(
                "asset/withdrawn",
                Status.Code.FAILED_PRECONDITION,
                "${d.documentId} was withdrawn (${w.requestedAt}): it is not registered again",
            )
        }

        val hasContent = !req.content.isEmpty
        val hasRef = req.contentRef.isNotEmpty()
        if (hasContent == hasRef) {
            throw AssetRefusedException(
                "asset/content",
                Status.Code.INVALID_ARGUMENT,
                "exactly one of content and content_ref",
            )
        }
        val bytes =
            if (hasContent) {
                req.content.toByteArray()
            } else {
                stage.find(req.contentRef)
                    ?: throw AssetRefusedException(
                        "asset/content-ref-missing",
                        Status.Code.NOT_FOUND,
                        "'${req.contentRef}' is not in docwh-stage",
                    )
            }
        val sha = sha256Hex(bytes)

        catalog.document(d.documentId, d.version)?.let { return existing(it, sha) }

        val assetId = assetIdOf(d.documentId, d.version)
        val assetRef = if (hasContent) stage.put(d.feed, assetId, d.originalName, d.mimeType, bytes) else req.contentRef
        val asset = AssetRecord(assetId, assetRef, d.feed, d.mimeType, d.originalName, Instant.now().toString())
        val doc = CatalogDocument(d, assetId, sha, req.initialBundleList)
        if (!catalog.register(asset, doc)) {
            // a concurrent registration of this version won the catalogue row: answer as if it had come first
            return existing(catalog.document(d.documentId, d.version)!!, sha)
        }
        log.info(
            "registered {}@{} (feed {}, {} bytes, {} recorded facts) as {}",
            d.documentId,
            d.version,
            d.feed,
            bytes.size,
            req.initialBundleCount,
            assetId,
        )
        return toAsset(catalog.get(assetId) ?: asset, d, plan(d, assetId), pending(loaded, d.feed))
    }

    /**
     * `asset/registry-pending` when the feed has families producing pack types the warehouse does not have yet;
     * `asset/marts-pending`, for every feed, while the pack's marts are not synced.
     */
    private fun pending(
        pack: org.tatrman.docwh.pipeline.manifest.Pack,
        feed: String,
    ): List<ResponseMessage> {
        val types =
            if (warehouse.typesReady()) {
                emptyList()
            } else {
                pack.feeds
                    .getValue(feed)
                    .processors
                    .filter { p -> p.produces.any { pack.registry.type(it.key)?.engine == false } }
                    .map { it.family }
            }
        return listOfNotNull(
            types.takeIf { it.isNotEmpty() }?.let {
                message(
                    Severity.WARNING,
                    "asset/registry-pending",
                    "the warehouse does not have the pack's types yet: ${it.joinToString()} are held until it does",
                )
            },
            if (warehouse.martsReady()) {
                null
            } else {
                message(
                    Severity.WARNING,
                    "asset/marts-pending",
                    "the warehouse's marts are not synced yet (MartSync ${warehouse.martsState()}): split is held",
                )
            },
        )
    }

    private fun existing(
        doc: CatalogDocument,
        sha: String,
    ): Asset {
        val d = doc.document
        val loaded = (pack as PackState.Loaded).pack
        if (loaded.frozenRegistration?.let { it.document != d || it.initialBundleList != doc.initialBundle } == true) {
            throw AssetRefusedException(
                "asset/frozen-registration",
                Status.Code.FAILED_PRECONDITION,
                "the existing registration is outside this frozen pack's scope",
            )
        }
        if (doc.contentSha256 != sha) {
            throw AssetRefusedException(
                "asset/version-conflict",
                Status.Code.ALREADY_EXISTS,
                "${d.documentId}@${d.version} was registered with other bytes (sha256 ${doc.contentSha256.take(
                    12,
                )}…); a change is a new version",
            )
        }
        val asset =
            catalog.get(doc.assetId)
                ?: error("catalogued document ${d.documentId}@${d.version} has no asset ${doc.assetId}")
        val existing =
            message(
                Severity.INFO,
                "asset/existing",
                "${d.documentId}@${d.version} was registered already with these bytes: its asset and plan are answered",
            )
        return toAsset(asset, d, plan(d, doc.assetId), listOf(existing) + pending(loaded, d.feed))
    }

    /** The document's plan id — planned now (with its ready steps dispatched) when the `pipeline` DB has none. */
    private fun plan(
        d: SourceDocument,
        assetId: String,
    ): String {
        val p = planner!!
        val graph = (pack as PackState.Loaded).pack.feeds.getValue(d.feed)
        return state!!.tx {
            val result = p.planDocument(this, d, assetId, graph)
            if (result.created) dispatcher?.dispatch(this, result.ready)
            result.plan.planId
        }
    }

    private fun checkBundle(
        bundle: List<Annotation>,
        registry: org.tatrman.docwh.pipeline.manifest.TypeRegistry,
    ) {
        bundle.forEachIndexed { i, a ->
            fun bad(why: String): Nothing =
                throw AssetRefusedException(
                    "asset/bundle-invalid",
                    Status.Code.INVALID_ARGUMENT,
                    "initial_bundle[$i]: $why",
                )
            val importer = IMPORT_PRODUCER.matches(a.producer)
            if (!importer) bad("producer '${a.producer}' is not import:<connector>@<version>")
            val ref = registry.resolve(a.type) ?: bad("type '${a.type}' is not in the registry")
            val recorded = ref.name == "Section" || ref.name == "Import" || ref.name.startsWith("Import.")
            if (!recorded) bad("type '${a.type}' is not Import.* or a Section hint")
            val raw = a.spansList.all { s -> s.unitId == -1L && s.start >= 0 && s.start < s.end }
            if (!raw) bad("a span is not {unit_id: -1, start < end} over the raw text")
        }
    }

    private fun toAsset(
        a: AssetRecord,
        d: SourceDocument,
        planId: String,
        messages: List<ResponseMessage>,
    ): Asset =
        Asset
            .newBuilder()
            .setId(a.id)
            .setAssetRef(a.assetRef)
            .setStagedAt(a.stagedAt)
            .setDocument(d)
            .setPlanId(planId)
            .addAllMessages(messages)
            .build()

    private fun message(
        severity: Severity,
        code: String,
        text: String,
    ): ResponseMessage =
        ResponseMessage
            .newBuilder()
            .setSeverity(severity)
            .setCode(code)
            .setHumanMessage(text)
            .build()

    companion object {
        private val IMPORT_PRODUCER = Regex("import:[a-z0-9][a-z0-9._-]*@[A-Za-z0-9._-]+")

        /** Deterministic, so a retried registration of one version lands on the same row. */
        fun assetIdOf(
            documentId: String,
            version: String,
        ): String = "a-" + sha256Hex("$documentId\u0000$version".toByteArray()).take(20)

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
                "%02x".format(it)
            }
    }
}
