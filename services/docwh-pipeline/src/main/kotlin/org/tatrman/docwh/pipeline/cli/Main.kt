// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.findOrSetObject
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.core.requireObject
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.groups.mutuallyExclusiveOptions
import com.github.ajalt.clikt.parameters.groups.required
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The REST mirror's base and bearer, shared by every verb. */
class Target(
    val url: String,
    val token: String,
) {
    private val pretty = Json { prettyPrint = true }

    fun call(
        method: HttpMethod,
        path: String,
        body: String? = null,
    ): String =
        runBlocking {
            HttpClient(CIO).use { http ->
                val r =
                    http.request(url.trimEnd('/') + path) {
                        this.method = method
                        if (token.isNotBlank()) bearerAuth(token)
                        body?.let {
                            contentType(ContentType.Application.Json)
                            setBody(it)
                        }
                    }
                val text = r.bodyAsText()
                if (!r.status.isSuccess()) {
                    throw PrintMessage(
                        "${r.status.value}: $text",
                        statusCode = 1,
                        printError = true,
                    )
                }
                runCatching {
                    pretty.encodeToString(
                        JsonElement.serializer(),
                        Json.parseToJsonElement(text),
                    )
                }.getOrDefault(text)
            }
        }
}

/**
 * `docwh-cli`: the operator surface from a shell — every verb one call of docwh-pipeline's REST mirror
 * (`http/OperatorRoutes.kt`), its JSON printed. `--url` defaults to `http://localhost:7280` (a port-forward), the bearer
 * is `DOCWH_PIPELINE_TOKEN` (a Keycloak access token with the caller's marts; `docwh-operator` for the writes).
 * `just docwh <verb> [args]` wraps it.
 */
class Docwh : CliktCommand(name = "docwh") {
    private val url by option("--url", help = "the REST mirror").default(
        System.getenv("DOCWH_PIPELINE_URL") ?: "http://localhost:7280",
    )
    private val token by option(
        "--token",
        help = "the bearer (default: \$DOCWH_PIPELINE_TOKEN)",
    ).default(System.getenv("DOCWH_PIPELINE_TOKEN").orEmpty())

    override fun run() {
        currentContext.findOrSetObject { Target(url, token) }
    }
}

private fun id(s: String) = s.encodeURLPathPart()

private fun q(vararg kv: Pair<String, String?>) =
    kv
        .filter {
            !it.second.isNullOrBlank()
        }.joinToString("&", prefix = "?") { "${it.first}=${it.second!!.encodeURLParameter()}" }
        .let {
            if (it ==
                "?"
            ) {
                ""
            } else {
                it
            }
        }

private abstract class Verb(
    name: String,
    private val about: String,
) : CliktCommand(name) {
    protected val target by requireObject<Target>()

    override fun help(context: Context) = about

    protected fun get(path: String) = echo(target.call(HttpMethod.Get, path))

    protected fun post(
        path: String,
        body: String = "",
    ) = echo(target.call(HttpMethod.Post, path, body))
}

private class Processors : Verb("processors", "the pack's processors (filter by --host / --feed / --role)") {
    val host by option()
    val feed by option()
    val role by option()

    override fun run() = get("/v1/processors" + q("host" to host, "feed" to feed, "role" to role))
}

private class GraphVerb : Verb("graph", "a feed's processing graph and its render plan") {
    val feed by argument()

    override fun run() = get("/v1/graph/${id(feed)}")
}

private class PlanVerb : Verb("plan", "a plan with its steps (a plan id, or --graph for the graph it pinned)") {
    val planId by argument()
    val graph by option("--graph", help = "the Graph the plan pinned").flag()

    override fun run() = get("/v1/plans/${id(planId)}" + if (graph) "/graph" else "")
}

private class Runs : Verb("runs", "runs by --document / --family / --visibility") {
    val document by option()
    val family by option()
    val visibility by option()
    val pageToken by option("--page-token")

    override fun run() =
        get(
            "/v1/runs" +
                q("documentId" to document, "family" to family, "visibility" to visibility, "pageToken" to pageToken),
        )
}

private class RunVerb : Verb("run", "one run (<step>/<attempt>)") {
    val runId by argument()

    override fun run() = get("/v1/runs/${id(runId)}")
}

private class Artefact : Verb("artefact", "a run's artefact (its protocol document)") {
    val runId by argument()

    override fun run() = get("/v1/runs/${id(runId)}/artefact")
}

private class Reprocess : Verb("reprocess", "a reprocessing job for a family at the loaded version (docwh-operator)") {
    val family by argument()
    val version by option()
    val scope by option(help = "scope_json: {\"feed\": …, \"documentIds\": […], \"subjectIds\": […]}")

    override fun run() =
        post(
            "/v1/reprocess",
            buildJsonObject {
                put("family", family)
                version?.let { put("version", it) }
                scope?.let { put("scopeJson", it) }
            }.toString(),
        )
}

private class Promote : Verb("promote", "promote a job (per document) or one run (docwh-operator)") {
    val what by mutuallyExclusiveOptions(
        option("--job").convert { "/v1/jobs/${id(it)}/promote" },
        option("--run").convert { "/v1/runs/${id(it)}/promote" },
    ).required()

    override fun run() = post(what)
}

private class Jobs :
    Verb("jobs", "the reprocessing jobs, newest first; with an id, that job (--affected: its affected set)") {
    val jobId by argument().optional()
    val affected by option("--affected", help = "the job's affected set").flag()

    override fun run() = get(jobId?.let { "/v1/jobs/${id(it)}" + if (affected) "/affected" else "" } ?: "/v1/jobs")
}

private class Approve : Verb("approve", "approve an estimated job: its candidate generation runs (docwh-operator)") {
    val jobId by argument()

    override fun run() = post("/v1/jobs/${id(jobId)}/approve")
}

private class Abort : Verb("abort", "abort a job; its candidate runs stay invisible (docwh-operator)") {
    val jobId by argument()

    override fun run() = post("/v1/jobs/${id(jobId)}/abort")
}

private class Retry : Verb("retry", "run a FAILED step again, or every FAILED step of a plan (docwh-operator)") {
    val what by mutuallyExclusiveOptions(
        option("--step").convert { "/v1/steps/${id(it)}/retry" },
        option("--plan").convert { "/v1/plans/${id(it)}/retry" },
    ).required()

    override fun run() = post(what)
}

private class Catalogue : Verb("catalogue", "feeds → documents → versions → plan states (your marts)") {
    val feed by option()

    override fun run() = get("/v1/catalogue" + q("feed" to feed))
}

private class LineageVerb : Verb("lineage", "an asset's lineage: runs, units, annotations, pages, record rows") {
    val assetId by argument()

    override fun run() = get("/v1/lineage/${id(assetId)}")
}

/** The command tree (the spec drives it against a live REST door). */
fun docwh(): CliktCommand =
    Docwh()
        .subcommands(
            Processors(),
            GraphVerb(),
            PlanVerb(),
            Runs(),
            RunVerb(),
            Artefact(),
            Reprocess(),
            Promote(),
            Jobs(),
            Approve(),
            Abort(),
            Retry(),
            Catalogue(),
            LineageVerb(),
        )

fun main(args: Array<String>) = docwh().main(args)
