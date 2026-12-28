// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import java.time.Instant

/** The shared part of the registry without a database. Several [Bundles] over one book are several replicas. */
class MemoryBook : BundleBook {
    /** Every bundle ever loaded, and when it was last used. */
    val rows = linkedMapOf<String, Pair<Bundle, Instant>>()
    val files = mutableMapOf<String, List<BundleFile>>()
    private var main: String? = null
    private val shared = linkedMapOf<String, SharedPreview>()

    @Synchronized
    override fun served(): BundleSlot? = main?.let { slot(it, null) }

    @Synchronized
    override fun previews(): List<BundleSlot> = shared.map { (id, preview) -> slot(id, preview) }

    private fun slot(
        id: String,
        preview: SharedPreview?,
    ): BundleSlot = rows.getValue(id).let { (bundle, at) -> BundleSlot(bundle.branch, id, at, preview) }

    @Synchronized
    override fun publish(
        bundle: Bundle,
        files: List<BundleFile>,
        expected: String?,
    ): Boolean {
        if (main != expected && main != bundle.id) return false
        store(bundle, files)
        main = bundle.id
        return true
    }

    @Synchronized
    override fun publishPreview(
        bundle: Bundle,
        files: List<BundleFile>,
        preview: SharedPreview,
        at: Instant,
    ) {
        store(bundle, files, at)
        shared.keys.removeAll { rows.getValue(it).first.branch == bundle.branch }
        shared[bundle.id] = preview
    }

    private fun store(
        bundle: Bundle,
        files: List<BundleFile>,
        usedAt: Instant = bundle.loadedAt,
    ) {
        rows[bundle.id] = bundle to usedAt
        this.files.putIfAbsent(bundle.id, files)
    }

    @Synchronized
    override fun stored(id: String): StoredBundle? {
        val bundle = rows[id]?.first ?: return null
        return files[id]?.let { StoredBundle(id, bundle.kind, bundle.branch, bundle.commit, bundle.author, it) }
    }

    @Synchronized
    override fun under(
        workflow: String,
        key: String,
    ): ByteArray? =
        HeldFiles.first(
            key,
            files.values
                .asSequence()
                .flatten()
                .filter { it.path.startsWith("automation/$workflow/") && it.path != WorkflowBundles.manifest(workflow) }
                .map { it.content },
        )

    @Synchronized
    override fun touch(
        id: String,
        at: Instant,
    ) {
        rows[id]?.let { rows[id] = it.first to at }
    }

    @Synchronized
    override fun evictPreviews(until: Instant) {
        shared.keys.removeAll { rows.getValue(it).second <= until }
    }
}
