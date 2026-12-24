-- SPDX-License-Identifier: Apache-2.0
-- Workflow runs in the ledger: a run of kind `workflow` is opened by POST /automation/requests under the caller's own
-- request id. `recipe` keeps the subject, as for every other kind: here the workflow's name. Its status uses the
-- existing words: `running`, then `closed` or `failed`; `result` holds what the caller reads.
-- Every new column is empty on the rows of the other kinds.
ALTER TABLE automation.runs DROP CONSTRAINT runs_kind_check;
ALTER TABLE automation.runs ADD CONSTRAINT runs_kind_check
    CHECK (kind IN ('recipe', 'query', 'perform', 'answer', 'import', 'workflow'));

ALTER TABLE automation.runs
    ADD COLUMN client               text,
    ADD COLUMN request_id           text,
    ADD COLUMN content_hash         text,
    ADD COLUMN key                  jsonb,
    ADD COLUMN workflow             text,
    ADD COLUMN workflow_fp          text,
    ADD COLUMN bundle_id            text,
    ADD COLUMN service_version      text,
    ADD COLUMN identity             text,
    ADD COLUMN caller_principal     text,
    ADD COLUMN caller_roles         jsonb,
    ADD COLUMN user_principal       text,
    ADD COLUMN user_roles           jsonb,
    ADD COLUMN deadline             timestamptz,
    ADD COLUMN callback_address     text,
    ADD COLUMN callback_correlation text,
    ADD COLUMN cancel_requested_at  timestamptz,
    ADD COLUMN cancel_by            text,
    ADD COLUMN partial              boolean,
    ADD COLUMN sealed_at            timestamptz,
    ADD COLUMN result               jsonb;

-- One run per request id of a client, whatever the run's end: another try is a new request.
CREATE UNIQUE INDEX runs_client_request ON automation.runs (client, request_id);
ALTER TABLE automation.runs ADD CONSTRAINT runs_workflow_complete CHECK (
    kind <> 'workflow' OR (client IS NOT NULL AND request_id IS NOT NULL AND content_hash IS NOT NULL
        AND key IS NOT NULL AND workflow IS NOT NULL AND deadline IS NOT NULL));
ALTER TABLE automation.runs ADD CONSTRAINT runs_sealed_with_result CHECK ((sealed_at IS NULL) = (result IS NULL));

-- The journal of effects: one row per step of a workflow run, by its path. "started" is committed before anything
-- leaves the service, and a row is finished at most once.
CREATE TABLE automation.effects (
    run_id                uuid        NOT NULL REFERENCES automation.runs (id),
    step_path             text        NOT NULL,
    kind                  text        NOT NULL,
    operation             text,
    write                 boolean     NOT NULL,
    retryable             boolean     NOT NULL,
    idempotency_key       text,
    state                 text        NOT NULL
        CHECK (state IN ('started', 'accepted', 'finished', 'failed', 'not_sent', 'held', 'not_confirmed', 'skipped',
                         'needs_approval')),
    held_by               text        CHECK (held_by IN ('cancel', 'deadline', 'pause')),
    attempt               integer     NOT NULL DEFAULT 1,
    -- What the step answers the engine: a step entered again answers the same.
    outcome               text        CHECK (outcome IN ('ok', 'failed', 'end', 'wait')),
    effect                text
        CHECK (effect IN ('done_confirmed', 'done_not_confirmed', 'refused', 'skipped', 'needs_approval')),
    effect_detail         jsonb,
    output                jsonb,
    -- Why the step failed, or the last exception that sent it back to the engine.
    error                 text,
    reference             text,
    completion_token_hash text,
    complete_by           timestamptz,
    next_poll_at          timestamptz,
    engine_instance       text,
    delivered_at          timestamptz,
    started_at            timestamptz NOT NULL DEFAULT clock_timestamp(),
    finished_at           timestamptz,
    replica               text        NOT NULL,
    PRIMARY KEY (run_id, step_path)
);

-- The sections of a workflow run's protocol, beside the nine of protocol/v1.
ALTER TABLE automation.run_protocol DROP CONSTRAINT run_protocol_section_check;
ALTER TABLE automation.run_protocol ADD CONSTRAINT run_protocol_section_check
    CHECK (section IN ('automation', 'islands', 'decision', 'actions', 'writes', 'people', 'turns', 'signals',
                       'receipts', 'request', 'step', 'result'));
