// SPDX-License-Identifier: Apache-2.0
package org.tatrman.metadata.read

import org.tatrman.metadata.refresh.BranchStorage
import org.tatrman.ttr.metadata.LoadIssue
import org.tatrman.ttr.metadata.SchemaBindings
import org.tatrman.ttr.metadata.source.FileBasedSource
import org.tatrman.ttr.metadata.source.LoadWarning
import org.tatrman.ttr.metadata.source.ModelSource
import org.tatrman.ttr.metadata.source.ModelStorage
import org.tatrman.ttr.metadata.source.SourceSnapshot
import java.nio.file.Path

/**
 * SB P2 S2.1 (SB-C2, C3, C7) — a `.ttr` model source whose db tables take their physical address from the
 * `[schemas.<handle>]` bindings of [manifest], the `modeler.toml` at the source's checkout root: a git source's checkout
 * above its `subdirectory`, a filesystem source's `path`. The storage lists only the subdirectory, so the loader is given
 * the bindings ([SchemaBindings.read], ttr-metadata 0.22.20) rather than finding them.
 *
 * The manifest is read at every load, after the storage has fetched. A git storage resets its checkout to the commit it
 * resolves in `fetchVersion`, so the manifest read is that commit's, and the model files are read at the same commit:
 * the load is given the fetched version instead of fetching a second time. No manifest, or one without `[schemas]`, is
 * no binding and no issue, and the load is exactly [FileBasedSource]'s (SB-C7). The manifest's own issues join the
 * source's, as `ttr-metadata load` reports them: an ERROR (malformed TOML, a binding of the wrong shape) as a load
 * error, which the strict swap refuses as `load --strict` does; a WARNING (`dialect = "mssql"`) as a warning.
 */
internal class SchemaBoundSource(
    private val sourceId: String,
    private val priority: Int,
    private val storage: ModelStorage,
    private val manifest: Path,
    private val layouts: Boolean = false,
) : ModelSource {
    override fun load(): SourceSnapshot {
        val files = if (storage is BranchStorage) Fetched(storage, storage.fetchVersion()) else storage
        val (bindings, issues) = SchemaBindings.read(manifest)
        val snapshot =
            FileBasedSource(
                sourceId = sourceId,
                priority = priority,
                storage = files,
                layouts = layouts,
                schemaBindings = bindings,
            ).load()
        if (issues.isEmpty()) return snapshot
        val (errors, warnings) =
            issues.partition { it.severity == LoadIssue.Severity.ERROR }.let { (errors, warnings) ->
                errors.map { it.toLoadWarning() } to warnings.map { it.toLoadWarning() }
            }
        return snapshot.copy(errors = snapshot.errors + errors, warnings = snapshot.warnings + warnings)
    }

    /** `ttr/<code>: …`, the prefix [LoadIssue.from] reads a load issue's code from. */
    private fun org.tatrman.ttr.metadata.LoadReportIssue.toLoadWarning() =
        LoadWarning(sourceId, file.orEmpty(), line, column, "ttr/$code: $message")
}

/** One storage version per load: [version] is what [inner] fetched; listing and reading go to [inner]. */
private class Fetched(
    private val inner: ModelStorage,
    private val version: String,
) : ModelStorage by inner {
    override fun fetchVersion(): String = version

    override fun fetchVersion(extensions: List<String>): String = version
}
