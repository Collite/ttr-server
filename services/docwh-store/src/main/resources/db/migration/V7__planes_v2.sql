-- DX-P1 S1.3 (contracts §1.5 V7) — the planes v2: the mart's retrieval profile, full text over pages, the units'
-- full text by language (Czech over lemmas), and the vector plane's node kinds. Both graph arms stay: graph_nodes/
-- graph_edges are the rollback arm until the AGE profile is certified (S1.2 T4), so nothing is dropped here.

-- The mart's retrieval profile (DX-D7 §2.5): a partial object, camelCase keys — chunking, k, graphHops,
-- weights {graph, vector, keyword}, parentReturn, mmr ("off" | λ), rerank ("off" | <family>), includePages. An absent
-- key falls back to docwh.store.retrieval.*; a getContext call's own profile wins over both.
ALTER TABLE notebooks ADD COLUMN IF NOT EXISTS retrieval_profile JSONB NOT NULL DEFAULT '{}'::jsonb;

-- Pages are searchable: title and Markdown body, language-neutral ('simple') — a page has no language of its own.
ALTER TABLE pages ADD COLUMN IF NOT EXISTS content_tsv TSVECTOR;

CREATE OR REPLACE FUNCTION pages_tsv_update() RETURNS trigger AS $$
BEGIN
    NEW.content_tsv := to_tsvector('simple', coalesce(NEW.title, '') || ' ' || coalesce(NEW.content_md, ''));
    RETURN NEW;
END
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS pages_tsv_trigger ON pages;
CREATE TRIGGER pages_tsv_trigger
    BEFORE INSERT OR UPDATE OF title, content_md ON pages
    FOR EACH ROW EXECUTE FUNCTION pages_tsv_update();

CREATE INDEX IF NOT EXISTS idx_pages_content_tsv ON pages USING GIN (content_tsv);

UPDATE pages SET content_md = content_md;

-- The units' full text by language (replaces V2's language-neutral parts_tsv_update): Czech is indexed over its
-- lemmas ('simple' — the lemmas are already the base forms), Czech without lemmas over its text ('simple', the v1
-- behaviour), English over its text with the English stemmer, anything else 'simple'. A unit's language is its
-- metadata `lang` ({"value": "cs"} — the metadata map's single-value form). Writing lemmas re-fires the trigger, so
-- a lemmatized unit becomes searchable by base form at once.
CREATE OR REPLACE FUNCTION units_tsv_update() RETURNS trigger AS $$
DECLARE
    lang TEXT := NEW.metadata -> 'lang' ->> 'value';
BEGIN
    NEW.content_tsv := CASE
        WHEN lang = 'cs' AND coalesce(NEW.content_lemmas, '') <> '' THEN to_tsvector('simple', NEW.content_lemmas)
        WHEN lang = 'en' THEN to_tsvector('english', coalesce(NEW.content_text, ''))
        ELSE to_tsvector('simple', coalesce(NEW.content_text, ''))
    END;
    RETURN NEW;
END
$$ LANGUAGE plpgsql;

-- V5 renamed V2's trigger to units_tsv_trigger where it existed; drop either name, then point it at the new function
DROP TRIGGER IF EXISTS units_tsv_trigger ON units;
DROP TRIGGER IF EXISTS parts_tsv_trigger ON units;
CREATE TRIGGER units_tsv_trigger
    BEFORE INSERT OR UPDATE OF content_text, content_lemmas, metadata ON units
    FOR EACH ROW EXECUTE FUNCTION units_tsv_update();
DROP FUNCTION IF EXISTS parts_tsv_update();

-- re-fire the trigger over every unit: the rows indexed by V2's rule get the language rule
UPDATE units SET content_text = content_text;

-- The vector plane's node kinds (DX-D7): a Chunk annotation or a page; the key itself moved in V5.
ALTER TABLE doc_vectors DROP CONSTRAINT IF EXISTS doc_vectors_node_kind_check;
ALTER TABLE doc_vectors ADD CONSTRAINT doc_vectors_node_kind_check CHECK (node_kind IN ('chunk', 'page'));
CREATE INDEX IF NOT EXISTS idx_doc_vectors_kind_run ON doc_vectors (node_kind, run_id);
