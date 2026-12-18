-- DX-P1 S1.2 — the graph plane v2, the adjacency half, and the concept mirror (contracts §1.3, §1.5 V6; DX-C-1).
--
-- The adjacency tables are the `docwh.store.storage.graph = adjacency` rollback arm and are never dropped (DX-C-1).
-- They now keep the whole GraphPort contract (review-158 F4, ⚑R158-D):
--  - an edge is identified by (from, to, kind) plus its `edge_key` (the `annotation_id` property; '' when keyless),
--    so two mentions of one concept in one unit are two rows;
--  - `properties` holds the edge's properties (MENTIONS carries the annotation's span), replaced on a re-relate;
--  - a concept node is keyed by its `qname` (kind 'concept', id 0) instead of the V4 fallback's kind
--    'concept:<qname>'. Edges name a concept endpoint the same way, in `from_qname` / `to_qname` ('' elsewhere).
-- The AGE half is V6_1, which is skipped where the `age` extension is absent.

-- ── graph_nodes: concepts keyed by qname ────────────────────────────────────────────────────────────────────────────
-- (each key is dropped before the rewrite: under the V4 key every concept would be the same (concept, 0))
ALTER TABLE graph_nodes ADD COLUMN qname TEXT NOT NULL DEFAULT '';
ALTER TABLE graph_nodes DROP CONSTRAINT graph_nodes_pkey;
UPDATE graph_nodes SET qname = substring(kind FROM 9), kind = 'concept', id = 0 WHERE kind LIKE 'concept:%';
ALTER TABLE graph_nodes ADD PRIMARY KEY (kind, id, qname);

-- ── graph_edges: concept endpoints, edge identity, properties ──────────────────────────────────────────────────────
ALTER TABLE graph_edges ADD COLUMN from_qname TEXT NOT NULL DEFAULT '',
                        ADD COLUMN to_qname   TEXT NOT NULL DEFAULT '',
                        ADD COLUMN edge_key   TEXT NOT NULL DEFAULT '',
                        ADD COLUMN properties JSONB NOT NULL DEFAULT '{}'::jsonb;
ALTER TABLE graph_edges DROP CONSTRAINT graph_edges_pkey;
UPDATE graph_edges SET from_qname = substring(from_kind FROM 9), from_kind = 'concept', from_id = 0
 WHERE from_kind LIKE 'concept:%';
UPDATE graph_edges SET to_qname = substring(to_kind FROM 9), to_kind = 'concept', to_id = 0
 WHERE to_kind LIKE 'concept:%';
ALTER TABLE graph_edges ADD PRIMARY KEY (from_kind, from_id, from_qname, to_kind, to_id, to_qname, kind, edge_key);

-- A walk reads edges in both directions (the S0.1 benchmark added the `to` side by hand).
DROP INDEX idx_graph_edges_from;
CREATE INDEX idx_graph_edges_from ON graph_edges (from_kind, from_id, from_qname, kind);
CREATE INDEX idx_graph_edges_to   ON graph_edges (to_kind, to_id, to_qname, kind);

-- ── the concept mirror (contracts §1.3 `Concept`, ⚑DX-6): a read-only copy of cn concepts, canon is the model text ──
-- Refreshed per model snapshot (ConceptMirror). A concept gone from the model keeps its row, status and old
-- snapshot_id: a MENTIONS edge may point at it, and nothing here is ever deleted.
CREATE TABLE concepts (
    qname       TEXT        PRIMARY KEY,
    kind        TEXT        NOT NULL,                 -- the cn stereotype: kind | role | event | phase | quality
    labels      JSONB       NOT NULL DEFAULT '{}'::jsonb,   -- {"cs": …, "en": …}
    status      TEXT        NOT NULL,                 -- PROMOTED | CANDIDATE
    snapshot_id TEXT        NOT NULL,                 -- the snapshot that last wrote the row
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
