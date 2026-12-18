-- DX-P2 S2.2 T2 — the `pipeline` DB (`docwh-pipeline-pg`, disposable: R-1b rebuilds it from the catalogue and the
-- warehouse's runs_visibility). contracts §2.6 + the S2.2 amendments (DX-C-5, reported): plans.kind / subject_id /
-- round / feed / registry_version (the Graph's, pinned; §2.6's graph_version) / source_id / document_unit_id;
-- steps.unit_id / attempt / visibility / not_before (the subject debounce) / error; runs.plan_id / error /
-- verdict_ids; applied_completions (the completion idempotency key); bundles (split's re-anchored initial bundle).
-- States are the proto's names (STEP_*, PLAN_*). V2 is pgmq 1.13.0 (vendored), V3 creates `done`.

CREATE TABLE documents (
    document_id   TEXT        NOT NULL,
    version       TEXT        NOT NULL,
    feed          TEXT        NOT NULL,
    subject_id    TEXT        NOT NULL DEFAULT '',
    asset_id      TEXT        NOT NULL,
    plan_id       TEXT        NOT NULL,
    plan_hash     TEXT        NOT NULL,
    status        TEXT        NOT NULL,
    registered_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (document_id, version)
);

CREATE TABLE plans (
    plan_id          TEXT        PRIMARY KEY,
    kind             TEXT        NOT NULL CHECK (kind IN ('document', 'subject')),
    document_id      TEXT        NOT NULL DEFAULT '',
    version          TEXT        NOT NULL DEFAULT '',
    subject_id       TEXT        NOT NULL DEFAULT '',
    feed             TEXT        NOT NULL,
    generation       TEXT        NOT NULL,
    round            INT         NOT NULL DEFAULT 1,
    status           TEXT        NOT NULL,
    registry_version TEXT        NOT NULL,
    plan_hash        TEXT        NOT NULL,
    source_id        BIGINT,
    document_unit_id BIGINT,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX plans_subject ON plans (subject_id, generation, kind) WHERE subject_id <> '';

CREATE TABLE steps (
    step_id      TEXT        PRIMARY KEY,
    plan_id      TEXT        NOT NULL REFERENCES plans (plan_id),
    family       TEXT        NOT NULL,
    version_hash TEXT        NOT NULL,
    unit_scope   TEXT        NOT NULL,
    unit_id      BIGINT,
    state        TEXT        NOT NULL,
    remaining    INT         NOT NULL DEFAULT 0 CHECK (remaining >= 0),
    depends_on   TEXT[]      NOT NULL DEFAULT '{}',
    when_expr    TEXT        NOT NULL DEFAULT '',
    run_id       TEXT,
    attempt      INT         NOT NULL DEFAULT 1,
    visibility   TEXT        NOT NULL,
    not_before   TIMESTAMPTZ,
    error        TEXT,
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX steps_plan ON steps (plan_id);
CREATE INDEX steps_ready ON steps (updated_at) WHERE state = 'STEP_READY';
CREATE INDEX steps_due ON steps (not_before) WHERE state = 'STEP_WAITING' AND not_before IS NOT NULL;

CREATE TABLE runs (
    run_id       TEXT        PRIMARY KEY,
    step_id      TEXT        NOT NULL,
    plan_id      TEXT        NOT NULL,
    family       TEXT        NOT NULL,
    version_hash TEXT        NOT NULL,
    document_id  TEXT        NOT NULL DEFAULT '',
    visibility   TEXT        NOT NULL,
    status       TEXT        NOT NULL DEFAULT '',  -- a CompletionStatus name; '' while the run is in flight
    worker       TEXT        NOT NULL DEFAULT '',
    started_at   TIMESTAMPTZ NOT NULL,
    finished_at  TIMESTAMPTZ,
    usage        JSONB,
    artefact_ref TEXT        NOT NULL DEFAULT '',
    annotations  INT         NOT NULL DEFAULT 0,
    generation   TEXT        NOT NULL,
    error        TEXT,
    verdict_ids  TEXT[]      NOT NULL DEFAULT '{}'
);
CREATE INDEX runs_document ON runs (document_id, family);

-- The completion idempotency key: a Completion is applied once per run id, in the transaction that applies it.
CREATE TABLE applied_completions (
    run_id     TEXT        PRIMARY KEY,
    applied_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- split's re-anchored initial bundle (⚑DX-P-14): the plan's `import` step carries its ref as the work item's bundleRef.
CREATE TABLE bundles (
    bundle_ref TEXT        PRIMARY KEY,
    plan_id    TEXT        NOT NULL REFERENCES plans (plan_id),
    body       JSONB       NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- S2.3 (runs, affected sets, artefacts) writes these; created here with the rest of §2.6.
CREATE TABLE reprocessing_jobs (
    job_id        TEXT        PRIMARY KEY,
    family        TEXT        NOT NULL,
    version_hash  TEXT        NOT NULL,
    generation    TEXT        NOT NULL,
    scope         JSONB,
    documents     BIGINT      NOT NULL DEFAULT 0,
    done          BIGINT      NOT NULL DEFAULT 0,
    cost_estimate NUMERIC,
    status        TEXT        NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE affected_sets (
    change_id    TEXT NOT NULL,
    family       TEXT NOT NULL,
    version_hash TEXT NOT NULL,
    document_id  TEXT NOT NULL,
    PRIMARY KEY (change_id, document_id)
);

CREATE TABLE run_artefacts (
    run_id     TEXT        PRIMARY KEY,
    protocol   JSONB       NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
