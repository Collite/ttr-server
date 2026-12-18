// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.exposed

import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager

/** [n] ids from the shared `corpus_node_id` sequence in one query, ascending (units and annotations share it). */
internal fun nextCorpusIds(n: Int): List<Long> =
    if (n == 0) {
        emptyList()
    } else {
        TransactionManager.current().exec(
            "SELECT nextval('corpus_node_id') AS id FROM generate_series(1, $n) ORDER BY 1",
        ) { rs ->
            val out = mutableListOf<Long>()
            while (rs.next()) out += rs.getLong("id")
            out
        } ?: error("corpus_node_id sequence returned no values")
    }
