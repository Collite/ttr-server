-- DX-P2 S2.3 T6 — Lineage v2 (contracts §2.5, ids only): asset → runs → units → annotations → pages → record rows.
-- The catalogue is durable (docwh-pg), so it is also what R-1b rebuilds the disposable `pipeline` DB from: a run's step
-- and generation say which step it answered. Rows are written as completions apply (the consumer) and as the compile
-- family writes its pages; every write is insert-only and idempotent.

ALTER TABLE lineage_runs ADD COLUMN step_id    TEXT NOT NULL DEFAULT '';
ALTER TABLE lineage_runs ADD COLUMN family     TEXT NOT NULL DEFAULT '';
ALTER TABLE lineage_runs ADD COLUMN generation TEXT NOT NULL DEFAULT '';
ALTER TABLE lineage_runs ADD COLUMN status     TEXT NOT NULL DEFAULT '';
CREATE INDEX lineage_runs_step ON lineage_runs (step_id);

-- the run that wrote the page (a redelivered compile finds its own pages and writes none twice)
ALTER TABLE lineage_pages ADD COLUMN run_id TEXT NOT NULL DEFAULT '';
CREATE INDEX lineage_pages_run ON lineage_pages (run_id) WHERE run_id <> '';

CREATE TABLE lineage_annotations (
    asset_id      TEXT   NOT NULL REFERENCES assets (id),
    annotation_id BIGINT NOT NULL,
    run_id        TEXT   NOT NULL,
    PRIMARY KEY (asset_id, annotation_id)
);

-- P3's record-etl reports its rows (an `outputs` section of RecordRowRefs); empty until then
CREATE TABLE lineage_records (
    asset_id          TEXT NOT NULL REFERENCES assets (id),
    entity            TEXT NOT NULL,
    row_id            TEXT NOT NULL,
    consolidation_run TEXT NOT NULL,
    PRIMARY KEY (asset_id, entity, row_id)
);
