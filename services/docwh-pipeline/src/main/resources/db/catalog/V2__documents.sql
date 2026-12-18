-- DX-P2 S2.2 T2/T3 — the durable catalogue (`docwh_catalogue` on docwh-pg, ⚑DX-P-12): what each registered document
-- version is (contracts §2.2 SourceDocument, R-56/R-57/R-59), the bytes it was registered with, and its recorded
-- facts. R-1b re-plans from here, so it cannot live in the disposable `docwh-pipeline-pg`. The three dates are kept
-- as the connector wrote them. `initial_bundle` (amendment, reported) is the connector's import annotations before
-- split re-anchors them — the re-plan needs them as much as the bytes.

CREATE TABLE documents (
    document_id    TEXT        NOT NULL,
    version        TEXT        NOT NULL,
    status         TEXT        NOT NULL DEFAULT '',
    created_at     TEXT        NOT NULL DEFAULT '',
    recorded_at    TEXT        NOT NULL DEFAULT '',
    received_at    TEXT        NOT NULL DEFAULT '',
    subject_id     TEXT        NOT NULL DEFAULT '',
    feed           TEXT        NOT NULL,
    mime_type      TEXT        NOT NULL,
    original_name  TEXT        NOT NULL,
    lang           TEXT        NOT NULL DEFAULT '',
    context        JSONB       NOT NULL DEFAULT '{}',
    asset_id       TEXT        NOT NULL REFERENCES assets (id),
    content_sha256 TEXT        NOT NULL,
    initial_bundle JSONB       NOT NULL DEFAULT '[]',
    registered_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (document_id, version)
);
CREATE INDEX documents_subject ON documents (subject_id) WHERE subject_id <> '';
CREATE UNIQUE INDEX documents_asset ON documents (asset_id);

-- Lineage v2 (contracts §2.5), ids only: S2.3 fills them as runs complete.
CREATE TABLE lineage_runs (
    asset_id TEXT NOT NULL REFERENCES assets (id),
    run_id   TEXT NOT NULL,
    PRIMARY KEY (asset_id, run_id)
);
CREATE TABLE lineage_units (
    asset_id TEXT   NOT NULL REFERENCES assets (id),
    unit_id  BIGINT NOT NULL,
    PRIMARY KEY (asset_id, unit_id)
);
CREATE TABLE lineage_pages (
    asset_id TEXT   NOT NULL REFERENCES assets (id),
    page_id  BIGINT NOT NULL,
    PRIMARY KEY (asset_id, page_id)
);
