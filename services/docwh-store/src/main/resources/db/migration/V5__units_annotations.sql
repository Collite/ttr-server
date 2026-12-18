-- DX-P1 S1.1 — units + the annotation plane (contracts §1.5 as amended by DX-C-1; ⚑DX-P-4: in place).
--
-- `parts` becomes `units`, the tree of a source: one DOCUMENT root (empty text, the title in its metadata) and, under
-- it, every v1 part as a SECTION unit that keeps its id, so citations survive (DX-D7: the tree is structural only).
-- Each section also gets one `Chunk` annotation spanning it (producer `migration`, one ACTIVE run per source,
-- `migration-v5-src-<source id>` — visibility is per run and P2 promotes per document, so a corpus-wide run would let
-- one document's re-chunk hide every other's; R179-B), and the vectors are re-keyed from the part to that annotation —
-- which is why the `doc_vectors` re-key moves here from V7. The v1 text is NFC-normalized first, as every load since
-- S1.1 is, so hashes and spans are of the NFC text.
-- contracts §1.5's `UPDATE … SET kind = 'chunk'` predates DX-D7 and is not applied: a v1 part is a section.
--
-- Flyway runs this in one transaction. The guards (IF [NOT] EXISTS, NOT EXISTS) make a re-run over a half-migrated
-- dev database a no-op instead of an error, so its state stays diagnosable. No AGE statements (S1.2's V6).

-- Span offsets are code points, and char_length counts code points only in a UTF8 database (bytes in SQL_ASCII):
-- refuse any other encoding rather than write wrong spans. docwh-pg is UTF8 (CNPG's initdb default).
DO $$
BEGIN
    IF current_setting('server_encoding') <> 'UTF8' THEN
        RAISE EXCEPTION 'docwh-store V5 needs a UTF8 database, this one is % (span offsets are code points)',
            current_setting('server_encoding');
    END IF;
END
$$;

-- ── the unit tree ────────────────────────────────────────────────────────────────────────────────────────────
ALTER TABLE IF EXISTS parts RENAME TO units;
ALTER INDEX IF EXISTS idx_parts_source RENAME TO idx_units_source;
ALTER INDEX IF EXISTS idx_parts_content_tsv RENAME TO idx_units_content_tsv;
-- the trigger followed the table; its function `parts_tsv_update` keeps its name until V7 rebuilds the tsv
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_trigger WHERE tgname = 'parts_tsv_trigger' AND tgrelid = 'units'::regclass) THEN
        ALTER TRIGGER parts_tsv_trigger ON units RENAME TO units_tsv_trigger;
    END IF;
END
$$;

ALTER TABLE units ADD COLUMN IF NOT EXISTS parent_id BIGINT NULL REFERENCES units(id) ON DELETE CASCADE,
                  ADD COLUMN IF NOT EXISTS content_lemmas TEXT NOT NULL DEFAULT '',
                  ADD COLUMN IF NOT EXISTS content_hash TEXT NOT NULL DEFAULT '';
ALTER TABLE units ALTER COLUMN kind SET DEFAULT 'section';

UPDATE units SET kind = 'section' WHERE kind = 'paragraph';
-- spans are code points of the NFC text (contracts §1.2), and v1 never normalized; normalize() needs UTF8 (guarded
-- above). The tsv trigger re-fires on the rows it changes.
UPDATE units SET content_text = normalize(content_text, NFC) WHERE content_text IS NOT NFC NORMALIZED;
-- the hash form of the shared fixtures (`unit.json`): "sha256:" + lowercase hex of the UTF-8 text
UPDATE units SET content_hash = 'sha256:' || encode(sha256(convert_to(content_text, 'UTF8')), 'hex')
 WHERE content_hash = '';

INSERT INTO units (source_id, idx, kind, content_text, metadata, content_hash)
SELECT s.id, 0, 'document', '', jsonb_build_object('title', jsonb_build_object('value', s.title)),
       'sha256:' || encode(sha256(''::bytea), 'hex')
  FROM sources s
 WHERE NOT EXISTS (SELECT 1 FROM units u WHERE u.source_id = s.id AND u.kind = 'document');

UPDATE units u SET parent_id = d.id
  FROM units d
 WHERE d.source_id = u.source_id AND d.kind = 'document' AND u.kind = 'section' AND u.parent_id IS NULL;

CREATE INDEX IF NOT EXISTS idx_units_parent ON units (parent_id, idx);

-- ── the annotation plane ─────────────────────────────────────────────────────────────────────────────────────
CREATE TABLE IF NOT EXISTS annotation_types (
    key           TEXT    PRIMARY KEY,
    tier          TEXT    NOT NULL,                 -- 'structural' | 'model'
    schema        JSONB   NOT NULL,                 -- JSON Schema 2020-12 for the payload
    unit_level    TEXT    NOT NULL,                 -- document | section | chunk | subject
    feeds_records BOOLEAN NOT NULL DEFAULT FALSE,   -- DX-D8; only a model type may
    version       TEXT    NOT NULL                  -- the registry version the row came from ('engine-1', a pack's)
);

CREATE TABLE IF NOT EXISTS annotations (
    id               BIGINT           PRIMARY KEY DEFAULT nextval('corpus_node_id'),
    unit_id          BIGINT           NOT NULL REFERENCES units(id) ON DELETE CASCADE,
    spans            JSONB            NOT NULL DEFAULT '[]'::jsonb,   -- [{unitId, start, end}], the proto JSON names
    type             TEXT             NOT NULL REFERENCES annotation_types(key),
    payload          JSONB            NOT NULL,
    producer         TEXT             NOT NULL,
    producer_version TEXT             NOT NULL DEFAULT '',
    run_id           TEXT             NOT NULL,
    derived_from     BIGINT[]         NOT NULL DEFAULT '{}',
    confidence       DOUBLE PRECISION NULL,
    created_at       TIMESTAMPTZ      NOT NULL DEFAULT now(),
    superseded_by    BIGINT           NULL REFERENCES annotations(id),
    reused_from      BIGINT           NULL
);
CREATE INDEX IF NOT EXISTS idx_annotations_unit_type ON annotations (unit_id, type) WHERE superseded_by IS NULL;
CREATE INDEX IF NOT EXISTS idx_annotations_run ON annotations (run_id);
CREATE INDEX IF NOT EXISTS idx_annotations_producer ON annotations (producer, producer_version);

-- visibility is a property of the run (P-2): CANDIDATE | ACTIVE | SHADOW on the wire, SUPERSEDED once replaced
CREATE TABLE IF NOT EXISTS runs_visibility (
    run_id     TEXT        PRIMARY KEY,
    visibility TEXT        NOT NULL,
    generation TEXT        NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- the Chunk type, inlined once from shared/proto/fixtures/dx/types/schemas/Chunk.schema.json; the service re-upserts
-- the whole engine registry (EngineTypes) at every boot, so this row only has to exist for the backfill below
INSERT INTO annotation_types (key, tier, schema, unit_level, feeds_records, version)
VALUES ('Chunk', 'structural',
        '{"$id":"ttr:types/Chunk","$schema":"https://json-schema.org/draft/2020-12/schema","additionalProperties":false,"description":"A retrieval chunk (DX-D7): spans over a section, the text sliced from the unit at use and never stored. The V5 backfill and the legacy load write only strategy and ordinal; a chunker writes the rest.","properties":{"context":{"additionalProperties":false,"properties":{"parentUnitId":{"type":"integer"},"prefix":{"type":"string"}},"type":"object"},"ordinal":{"minimum":0,"type":"integer"},"overlapWithPrev":{"minimum":0,"type":"integer"},"paramsHash":{"type":"string"},"strategy":{"minLength":1,"type":"string"},"tokenCount":{"minimum":0,"type":"integer"}},"required":["strategy","ordinal"],"title":"Chunk","type":"object"}'::jsonb,
        'section', FALSE, 'engine-1')
ON CONFLICT (key) DO NOTHING;

-- one migration Chunk per non-empty v1 section, spanning it whole: [0, code points) — char_length counts code points;
-- the run is its source's (R179-B)
INSERT INTO annotations (unit_id, spans, type, payload, producer, producer_version, run_id)
SELECT u.id,
       jsonb_build_array(jsonb_build_object('unitId', u.id, 'start', 0, 'end', char_length(u.content_text))),
       'Chunk', jsonb_build_object('strategy', 'v1-paragraph', 'ordinal', 0), 'migration', '',
       'migration-v5-src-' || u.source_id
  FROM units u
 WHERE u.kind = 'section' AND char_length(u.content_text) > 0
   AND NOT EXISTS (SELECT 1 FROM annotations a WHERE a.unit_id = u.id AND a.producer = 'migration')
 ORDER BY u.id;

INSERT INTO runs_visibility (run_id, visibility)
SELECT DISTINCT run_id, 'ACTIVE' FROM annotations WHERE producer = 'migration'
ON CONFLICT (run_id) DO NOTHING;

-- ── the vectors: re-keyed from the part to its migration Chunk (contracts §1.5's V7 lines, moved here) ─────────
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM information_schema.columns
                WHERE table_schema = current_schema() AND table_name = 'doc_vectors' AND column_name = 'part_id') THEN
        ALTER TABLE doc_vectors RENAME COLUMN part_id TO node_id;
    END IF;
END
$$;
ALTER TABLE doc_vectors DROP CONSTRAINT IF EXISTS doc_vectors_part_id_fkey;
ALTER TABLE doc_vectors DROP CONSTRAINT IF EXISTS doc_vectors_pkey;
ALTER TABLE doc_vectors ADD COLUMN IF NOT EXISTS node_kind TEXT NOT NULL DEFAULT 'chunk',
                        ADD COLUMN IF NOT EXISTS run_id TEXT NOT NULL DEFAULT '';
-- each vector takes its chunk's id and run; ids come from one sequence, so an annotation id is never a unit id: a
-- second run of this UPDATE matches nothing
UPDATE doc_vectors dv SET node_id = a.id, run_id = a.run_id
  FROM annotations a
 WHERE dv.node_kind = 'chunk' AND a.unit_id = dv.node_id AND a.producer = 'migration' AND a.type = 'Chunk';
-- no later insert may inherit a run: PgVectorAdapter always writes run_id
ALTER TABLE doc_vectors ALTER COLUMN run_id DROP DEFAULT;
ALTER TABLE doc_vectors ADD PRIMARY KEY (node_kind, node_id, model_id, model_version);

-- ── the adjacency graph: kind 'part' is 'unit'; the document roots join it under their source ─────────────────
UPDATE graph_nodes SET kind = 'unit' WHERE kind = 'part';
UPDATE graph_edges SET from_kind = 'unit' WHERE from_kind = 'part';
UPDATE graph_edges SET to_kind = 'unit' WHERE to_kind = 'part';
INSERT INTO graph_nodes (kind, id)
SELECT 'unit', d.id FROM units d
 WHERE d.kind = 'document' AND EXISTS (SELECT 1 FROM graph_nodes n WHERE n.kind = 'source' AND n.id = d.source_id)
ON CONFLICT DO NOTHING;
INSERT INTO graph_edges (from_kind, from_id, to_kind, to_id, kind, weight)
SELECT 'source', d.source_id, 'unit', d.id, 'CONTAINS', 0
  FROM units d
 WHERE d.kind = 'document' AND EXISTS (SELECT 1 FROM graph_nodes n WHERE n.kind = 'source' AND n.id = d.source_id)
ON CONFLICT DO NOTHING;
