-- DX-P2 S2.3 T2/T6 — the runs lifecycle and the operator's reads (contracts §2.4, §2.6; amendments reported).
--  - plans.rerun: the families a reprocessing generation re-runs (its work items' `consume.generationProducers`);
--  - steps.reused: a generation's step that points at the live run instead of running (REUSED by reference);
--  - runs.superseded_by: the run a promotion replaced this one with (the warehouse's runs_visibility is the truth);
--  - changes + affected_sets.{version, plan_id, state}: one change per job, one row per affected document, resumable;
--  - reprocessing_jobs.{change_id, priority, verdict, report_ref, updated_at};
--  - processor_versions / registry_versions: every manifest and registry a plan was made with, so a step queued
--    before a pack change is still served the version it carries (`GET /v1/processors/{family}?versionHash=`,
--    `GET /v1/registry/{version}`, the S2.2 carry);
--  - the generation and job sequences.

ALTER TABLE plans ADD COLUMN rerun TEXT[] NOT NULL DEFAULT '{}';
ALTER TABLE steps ADD COLUMN reused BOOLEAN NOT NULL DEFAULT false;
ALTER TABLE runs ADD COLUMN superseded_by TEXT;
CREATE INDEX runs_step ON runs (step_id);

CREATE TABLE changes (
    change_id           TEXT        PRIMARY KEY,
    family              TEXT        NOT NULL,
    version_hash        TEXT        NOT NULL,
    visibility          TEXT        NOT NULL,
    families_transitive TEXT[]      NOT NULL,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);

ALTER TABLE affected_sets ADD COLUMN version TEXT NOT NULL DEFAULT '';
ALTER TABLE affected_sets ADD COLUMN plan_id TEXT;
ALTER TABLE affected_sets ADD COLUMN state TEXT NOT NULL DEFAULT 'pending'
    CHECK (state IN ('pending', 'planned', 'promoted', 'skipped'));

ALTER TABLE reprocessing_jobs ADD COLUMN change_id TEXT NOT NULL DEFAULT '';
ALTER TABLE reprocessing_jobs ADD COLUMN priority TEXT NOT NULL DEFAULT 'lo';
ALTER TABLE reprocessing_jobs ADD COLUMN verdict TEXT;
ALTER TABLE reprocessing_jobs ADD COLUMN report_ref TEXT;
ALTER TABLE reprocessing_jobs ADD COLUMN updated_at TIMESTAMPTZ NOT NULL DEFAULT now();

CREATE TABLE processor_versions (
    family       TEXT        NOT NULL,
    version_hash TEXT        NOT NULL,
    processor    JSONB       NOT NULL,   -- the `Processor` message as proto JSON (manifest_yaml included)
    first_seen   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (family, version_hash)
);

CREATE TABLE registry_versions (
    version    TEXT        PRIMARY KEY,
    body       JSONB       NOT NULL,     -- {version, types: [{key, tier, schemaJson, unitLevel, feedsRecords}]}
    first_seen TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE SEQUENCE generations START 1;
CREATE SEQUENCE jobs START 1;
