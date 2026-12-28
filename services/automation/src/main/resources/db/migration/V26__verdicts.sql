-- SPDX-License-Identifier: Apache-2.0
-- The verdicts of a workflow run's decisions, one row per candidate, and one per matching row of a table in which all of
-- them count. They are written in the transaction that finishes the step, and replace what the step left before.
CREATE TABLE automation.verdict_rows (
    run_id         uuid    NOT NULL REFERENCES automation.runs (id),
    step_path      text    NOT NULL,
    -- SHA-256 of the candidate in its canonical form.
    candidate_hash text    NOT NULL,
    -- 0, 1, … among the rows of a candidate.
    ordinal        integer NOT NULL CHECK (ordinal >= 0),
    candidate      jsonb   NOT NULL,
    route          text,
    because        text,
    "values"       jsonb   NOT NULL,
    -- Why the candidate got no route: `{"reason", "names"}`.
    refused        jsonb   CHECK (refused IS NULL OR route IS NULL),
    PRIMARY KEY (run_id, step_path, candidate_hash, ordinal)
);

ALTER TABLE automation.effects
    -- The kind of the run's failure when it is another than `step`: a step entered again fails in the same way.
    ADD COLUMN failure_kind text,
    -- What the run's result says of a decision: `{"decisions", "refused"}`.
    ADD COLUMN verdicts     jsonb;

-- Every section a workflow run's protocol can have.
ALTER TABLE automation.run_protocol DROP CONSTRAINT run_protocol_section_check;
ALTER TABLE automation.run_protocol ADD CONSTRAINT run_protocol_section_check
    CHECK (section IN ('automation', 'islands', 'decision', 'actions', 'writes', 'people', 'turns', 'signals',
                       'receipts', 'request', 'admission', 'cancel', 'pins', 'step', 'result', 'addendum'));
