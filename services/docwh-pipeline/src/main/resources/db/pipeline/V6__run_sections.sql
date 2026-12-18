-- DX-P3 T8f, review-182 C3 (✅T8f-A): docproc's staged run. Before a run's warehouse load commits, docproc writes the
-- run's protocol sections and its completion here; a redelivery that finds the load committed (the worker lost before
-- its ack) writes the artefact from this row; the completion's transaction (run_artefacts + `done` + the ack) deletes
-- it. docproc is the only reader and writer. The pipeline never deletes a work message, so on docproc 0.11.1+ every
-- staged run ends in that completion, and a row outlives its run only while the run's message is still leased or
-- queued. The exception is a version mix: a run staged by 0.11.1 and completed by an older docproc (a rollback, a mixed
-- rollout) recovers `sections-lost` and keeps its row, which nothing reaps yet. A dropped `pipeline` schema (R-1b)
-- loses the staged rows too, and docproc then recovers as before (`errors.recovery: sections-lost`).
CREATE TABLE run_sections (
    run_id     TEXT        PRIMARY KEY,
    sections   JSONB       NOT NULL,
    completion JSONB       NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
