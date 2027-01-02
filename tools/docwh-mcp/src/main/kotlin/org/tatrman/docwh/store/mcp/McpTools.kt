// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.mcp

import io.ktor.http.HttpStatusCode
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.tatrman.docwh.store.mcp.rls.MartRls
import org.tatrman.docwh.store.mcp.rls.MartScope

/**
 * The `library.*` tool surface — thin forwards to docwh-store.
 * Each tool maps its args to a [ForwardSpec] (via [LibrarySpecs]) and the
 * [LibraryForwarder] issues the call carrying the caller bearer.
 *
 * The caller forwards the on-behalf-of bearer through the `bearer` argument.
 *
 * A mart write (`library.createNotebook`, scope ADMIN_WRITE) uses Store's service identity.
 * Once [rlsGuard]'s admin check has allowed the caller, it is forwarded with [storeServiceToken] in place of
 * the caller's bearer. Without a guard or service token, the caller's
 * bearer goes, and the store refuses it: an unchecked caller never gets the service identity.
 */
class McpTools(
    private val forwarder: LibraryForwarder,
    private val rlsGuard: org.tatrman.docwh.store.mcp.rls.MartRlsGuard? = null,
    private val storeServiceToken: String = "",
) {
    private fun schema(
        vararg required: String,
        block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
    ) = ToolSchema(properties = kotlinx.serialization.json.buildJsonObject(block), required = required.toList())

    val getContext =
        Tool(
            name = "library.getContext",
            description =
                "Concept-aware, citation-bearing RAG context for a notebook (mart): cited chunks (and " +
                    "compiled pages) of the mart's active chunking. With GraphRAG enabled, pass `conceptIds` " +
                    "(e.g. cn.NegativeReview) to find sections that mention those concepts and pages about them. " +
                    "Each chunk carries unitId, chunkId, span (code points in its " +
                    "section) and mentionIds; partId is unitId under its old name (deprecated). `profile` " +
                    "overrides the mart's retrieval profile for this call.",
            inputSchema =
                schema("notebookId", "query") {
                    putJsonObject("notebookId") { put("type", "string") }
                    putJsonObject("query") { put("type", "string") }
                    putJsonObject("conceptIds") {
                        put("type", "array")
                        putJsonObject("items") { put("type", "string") }
                    }
                    putJsonObject("includePages") { put("type", "boolean") }
                    putJsonObject("profile") {
                        put("type", "object")
                        putJsonObject("properties") {
                            putJsonObject("chunking") { put("type", "string") }
                            putJsonObject("k") {
                                put("type", "integer")
                                put("minimum", 1)
                                put("maximum", 50)
                            }
                            putJsonObject("graphHops") {
                                put("type", "integer")
                                put("minimum", 0)
                                put("maximum", 3)
                            }
                            putJsonObject("weights") {
                                put("type", "object")
                                putJsonObject("properties") {
                                    listOf(
                                        "graph",
                                        "vector",
                                        "keyword",
                                    ).forEach { putJsonObject(it) { put("type", "number") } }
                                }
                            }
                            putJsonObject("parentReturn") { put("type", "boolean") }
                            putJsonObject("mmr") { put("description", "\"off\" or λ in [0, 1]") }
                            putJsonObject("rerank") { put("type", "string") }
                            putJsonObject("includePages") { put("type", "boolean") }
                        }
                    }
                    putJsonObject("k") { put("type", "integer") }
                    putJsonObject("graphHops") { put("type", "integer") }
                    putJsonObject("vectorBoost") { put("type", "boolean") }
                    putJsonObject("bearer") { put("type", "string") }
                },
        )

    val search =
        Tool(
            name = "library.search",
            description = "Keyword / metadata search within a notebook (mart).",
            inputSchema =
                schema("notebookId") {
                    putJsonObject("notebookId") { put("type", "string") }
                    putJsonObject("text") { put("type", "string") }
                    putJsonObject("bearer") { put("type", "string") }
                },
        )

    val findSimilar =
        Tool(
            name = "library.findSimilar",
            description = "Vector similarity within a mart: the chunks and/or compiled pages nearest the text.",
            inputSchema =
                schema("notebookId", "query") {
                    putJsonObject("notebookId") { put("type", "string") }
                    putJsonObject("query") { put("type", "string") }
                    putJsonObject("k") { put("type", "integer") }
                    putJsonObject("nodeKinds") {
                        put("type", "array")
                        putJsonObject("items") {
                            put("type", "string")
                            put(
                                "enum",
                                buildJsonArray {
                                    add("chunk")
                                    add("page")
                                },
                            )
                        }
                    }
                    putJsonObject("bearer") { put("type", "string") }
                },
        )

    val getPage =
        Tool(
            name = "library.getPage",
            description = "A compiled wiki page (markdown + concept_ref) by id, scoped to a mart.",
            inputSchema =
                schema("id", "notebookId") {
                    putJsonObject("id") { put("type", "string") }
                    putJsonObject("notebookId") { put("type", "string") }
                    putJsonObject("bearer") { put("type", "string") }
                },
        )

    val traverse =
        Tool(
            name = "library.traverse",
            description =
                "Walk the mart's graph from a node (`fromNodeId`: a unit, page or source) or a concept " +
                    "(`fromQname`), over `edges` (empty = every kind) for `hops` (1..3, default 2). Limits: a walk " +
                    "the graph's schema expands into more than 600 labelled paths is refused (400 traverse/too-wide " +
                    "— narrow `edges` or `hops` rather than retrying; only a page at 3 hops over nearly every kind " +
                    "gets there); the answer lists the 500 nearest nodes (traverse/nodes-truncated) and the edges " +
                    "among them only up to 200 nodes (traverse/edges-omitted). Each node carries its `distance`, " +
                    "the least hop count from the start.",
            inputSchema =
                schema("notebookId") {
                    putJsonObject("fromNodeId") { put("type", "integer") }
                    putJsonObject("fromQname") { put("type", "string") }
                    putJsonObject("edges") {
                        put("type", "array")
                        putJsonObject("items") { put("type", "string") }
                    }
                    putJsonObject("hops") { put("type", "integer") }
                    putJsonObject("notebookId") { put("type", "string") }
                    putJsonObject("bearer") { put("type", "string") }
                },
        )

    val getSource =
        Tool(
            name = "library.getSource",
            description = "A source + its parts within a mart (Drilldown target).",
            inputSchema =
                schema("id", "notebookId") {
                    putJsonObject("id") { put("type", "string") }
                    putJsonObject("notebookId") { put("type", "string") }
                    putJsonObject("bearer") { put("type", "string") }
                },
        )

    val listNotebooks =
        Tool(
            name = "library.listNotebooks",
            description =
                "Marts (notebooks) visible to the caller, each with its walk fields: `nodeCount` (its units, and " +
                    "its pages when it includes pages), `graphHops` (its retrieval profile's hop count; 0 = no " +
                    "concept plane), `includePages` and `conceptFloor` (the store's concept floor).",
            inputSchema = schema { putJsonObject("bearer") { put("type", "string") } },
        )

    val createNotebook =
        Tool(
            name = "library.createNotebook",
            description = "Create a mart (ops/admin at v1).",
            inputSchema =
                schema("displayName") {
                    putJsonObject("displayName") { put("type", "string") }
                    putJsonObject("bearer") { put("type", "string") }
                },
        )

    val listAnnotations =
        Tool(
            name = "library.listAnnotations",
            description =
                "A mart's annotations (Mention, Statement, Chunk, …) — of active runs unless activeOnly=false — by " +
                    "source, unit, types (`Mention[kind]` selects a payload kind), producers or run; paged (pageToken).",
            inputSchema =
                schema("notebookId") {
                    putJsonObject("notebookId") { put("type", "string") }
                    putJsonObject("sourceId") { put("type", "integer") }
                    putJsonObject("unitId") { put("type", "integer") }
                    putJsonObject("types") {
                        put("type", "array")
                        putJsonObject("items") { put("type", "string") }
                    }
                    putJsonObject("producers") {
                        put("type", "array")
                        putJsonObject("items") { put("type", "string") }
                    }
                    putJsonObject("runId") { put("type", "string") }
                    putJsonObject("activeOnly") { put("type", "boolean") }
                    putJsonObject("pageSize") { put("type", "integer") }
                    putJsonObject("pageToken") { put("type", "string") }
                    putJsonObject("bearer") { put("type", "string") }
                },
        )

    val getAnnotation =
        Tool(
            name = "library.getAnnotation",
            description = "One annotation by id (spans, payload, producer, run), scoped to a mart.",
            inputSchema =
                schema("id", "notebookId") {
                    putJsonObject("id") { put("type", "integer") }
                    putJsonObject("notebookId") { put("type", "string") }
                    putJsonObject("bearer") { put("type", "string") }
                },
        )

    val getUnit =
        Tool(
            name = "library.getUnit",
            description =
                "One unit of a source's tree (document or section: its text, kind, parent, children), scoped to a mart.",
            inputSchema =
                schema("id", "notebookId") {
                    putJsonObject("id") { put("type", "integer") }
                    putJsonObject("notebookId") { put("type", "string") }
                    putJsonObject("bearer") { put("type", "string") }
                },
        )

    val getConcept =
        Tool(
            name = "library.getConcept",
            description =
                "A mirrored cn concept by qname (kind, labels, status) — the model's vocabulary, not mart data.",
            inputSchema =
                schema("qname") {
                    putJsonObject("qname") { put("type", "string") }
                    putJsonObject("bearer") { put("type", "string") }
                },
        )

    // The Library's two entry lists
    val listPages =
        Tool(
            name = "library.listPages",
            description =
                "A mart's compiled wiki pages (id, kind, title, conceptRef, updatedAt — no content; " +
                    "library.getPage reads one), ordered kind (ENTITY, CONCEPT, SUMMARY, OVERVIEW) · title · id, " +
                    "optionally of one kind. Paged: up to `limit` (default 100, at most 200) per call; pass the " +
                    "answer's nextPageToken as pageToken until it is empty.",
            inputSchema =
                schema("notebookId") {
                    putJsonObject("notebookId") { put("type", "string") }
                    putJsonObject("kind") {
                        put("type", "string")
                        put(
                            "enum",
                            buildJsonArray {
                                add("ENTITY")
                                add("CONCEPT")
                                add("SUMMARY")
                                add("OVERVIEW")
                            },
                        )
                    }
                    putJsonObject("pageToken") { put("type", "string") }
                    putJsonObject("limit") {
                        put("type", "integer")
                        put("minimum", 0)
                        put("maximum", 200)
                    }
                    putJsonObject("bearer") { put("type", "string") }
                },
        )

    val listSources =
        Tool(
            name = "library.listSources",
            description =
                "A mart's sources (documents: id, title, mime type, metadata — no units; library.getSource reads " +
                    "one with its units), ordered title · id. Paged: up to `limit` (default 100, at most 200) per " +
                    "call; pass the answer's nextPageToken as pageToken until it is empty.",
            inputSchema =
                schema("notebookId") {
                    putJsonObject("notebookId") { put("type", "string") }
                    putJsonObject("pageToken") { put("type", "string") }
                    putJsonObject("limit") {
                        put("type", "integer")
                        put("minimum", 0)
                        put("maximum", 200)
                    }
                    putJsonObject("bearer") { put("type", "string") }
                },
        )

    val all =
        listOf(
            getContext,
            search,
            findSimilar,
            getPage,
            traverse,
            getSource,
            listNotebooks,
            createNotebook,
            listAnnotations,
            getAnnotation,
            getUnit,
            getConcept,
            listPages,
            listSources,
        )

    /** Route a tool call to its forward spec + issue it. */
    suspend fun dispatch(
        toolName: String,
        request: CallToolRequest,
    ): CallToolResult {
        val args = request.arguments ?: kotlinx.serialization.json.JsonObject(emptyMap())
        val bearer = (args["bearer"] as? kotlinx.serialization.json.JsonPrimitive)?.content

        // the args first: a refused one (an id that is not a number) reaches nothing, not even the RLS check's ACL read
        val spec =
            try {
                LibrarySpecs.checkMart(args)
                specOf(toolName, args)
            } catch (e: InvalidArgException) {
                return refused("INVALID_ARGUMENT", e.message ?: "invalid argument")
            }

        // Mart RLS at the edge — deny BEFORE the store is touched.
        rlsGuard?.check(toolName, args, bearer)?.let { decision ->
            if (decision is org.tatrman.docwh.store.mcp.rls.RlsDecision.Deny) {
                return refused("PERMISSION_DENIED", decision.reason)
            }
        }

        val scope = MartRls.scopeOf(toolName)
        val adminWrite = rlsGuard != null && storeServiceToken.isNotBlank() && scope == MartScope.ADMIN_WRITE
        val result = forwarder.forward(spec, if (adminWrite) storeServiceToken else bearer)
        val body = structured(result.body)
        if (scope == MartScope.CALLER_SCOPED &&
            result.status == HttpStatusCode.Unauthorized.value &&
            body["error"] == JsonPrimitive("notebook_identity_required")
        ) {
            return refused("PERMISSION_DENIED", "an authenticated caller is required")
        }
        return CallToolResult(
            content = listOf(TextContent(result.body)),
            structuredContent = body,
            isError = result.status >= 400,
        )
    }

    private fun refused(
        error: String,
        detail: String,
    ): CallToolResult {
        val structured =
            buildJsonObject {
                put("error", error)
                // The shared wrapper logs `errorCode`; the callers read `error`. Both carry the code.
                put("errorCode", error)
                put("detail", detail)
            }
        return CallToolResult(
            content = listOf(TextContent(structured.toString())),
            structuredContent = structured,
            isError = true,
        )
    }

    private fun specOf(
        toolName: String,
        args: JsonObject,
    ): ForwardSpec =
        when (toolName) {
            "library.getContext" -> LibrarySpecs.getContext(args)
            "library.search" -> LibrarySpecs.search(args)
            "library.findSimilar" -> LibrarySpecs.findSimilar(args)
            "library.getPage" -> LibrarySpecs.getPage(args)
            "library.traverse" -> LibrarySpecs.traverse(args)
            "library.getSource" -> LibrarySpecs.getSource(args)
            "library.listNotebooks" -> LibrarySpecs.listNotebooks()
            "library.createNotebook" -> LibrarySpecs.createNotebook(args)
            "library.listAnnotations" -> LibrarySpecs.listAnnotations(args)
            "library.getAnnotation" -> LibrarySpecs.getAnnotation(args)
            "library.getUnit" -> LibrarySpecs.getUnit(args)
            "library.getConcept" -> LibrarySpecs.getConcept(args)
            "library.listPages" -> LibrarySpecs.listPages(args)
            "library.listSources" -> LibrarySpecs.listSources(args)
            else -> error("unknown tool: $toolName")
        }

    /**
     * MCP outputs ride `structuredContent` per the MCP spec, not a
     * hand-rolled JSON in `content[0].text`. The store returns a JSON object or
     * array; a top-level array (or a non-JSON body) is wrapped so the field is
     * always a JSON object as the spec requires.
     */
    private fun structured(body: String): JsonObject =
        runCatching { Json.parseToJsonElement(body) }
            .getOrNull()
            .let { el ->
                (el as? JsonObject) ?: buildJsonObject { if (el != null) put("result", el) else put("raw", body) }
            }
}
