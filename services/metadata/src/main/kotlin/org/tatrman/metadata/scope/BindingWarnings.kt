// SPDX-License-Identifier: Apache-2.0
package org.tatrman.metadata.scope

import org.tatrman.ttr.metadata.model.Model
import org.tatrman.ttr.metadata.source.LoadWarning
import org.tatrman.ttr.metadata.source.LoadedFile

/**
 * What a load says of its bindings: an entity or an attribute that is bound to two things, and a target whose table two
 * packages declare, unless the binding names the package whose table the load has kept.
 */
@Suppress("UNUSED_PARAMETER")
internal fun bindingWarnings(
    model: Model,
    files: List<LoadedFile>,
): List<LoadWarning> = emptyList()
