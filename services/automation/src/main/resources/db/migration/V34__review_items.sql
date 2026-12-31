-- SPDX-License-Identifier: Apache-2.0
-- What share of a route's decisions a person looks at, as it was when the run was admitted: `{"<route>": "<rate>"}`, the
-- rate as a decimal in a text. Null for a run whose deployment asks for none, and for one of an earlier version: nothing
-- of these is drawn.
ALTER TABLE automation.runs ADD COLUMN review jsonb;

-- The decisions that were drawn for a person, one row for a candidate of a step. A row is written in the transaction that
-- seals its run. Its verdict is written once, and nothing in the run changes by it.
CREATE TABLE automation.review_items (
    id               uuid          PRIMARY KEY DEFAULT gen_random_uuid(),
    run_id           uuid          NOT NULL REFERENCES automation.runs (id),
    step_path        text          NOT NULL,
    -- As in `verdict_rows`.
    candidate_hash   text          NOT NULL,
    candidate        jsonb         NOT NULL,
    -- Of several verdicts of the candidate the one whose route has the highest rate.
    route            text          NOT NULL,
    because          text,
    rate             numeric(5, 4) NOT NULL CHECK (rate BETWEEN 0 AND 1),
    drawn_at         timestamptz   NOT NULL,
    -- After it the item is in no list and takes no verdict.
    kept_until       timestamptz   NOT NULL,
    verdict          text          CHECK (verdict IN ('confirmed', 'wrong')),
    note             text          CHECK (char_length(note) <= 500),
    -- The person's name as it was; who they are is what the realm calls them.
    reviewer         text,
    reviewer_issuer  text,
    reviewer_subject text,
    at               timestamptz,
    CONSTRAINT review_items_once UNIQUE (run_id, step_path, candidate_hash),
    CONSTRAINT review_items_verdict_check
        CHECK (num_nulls(verdict, reviewer, reviewer_issuer, reviewer_subject, at) IN (0, 5)
               AND (verdict IS NOT NULL OR note IS NULL))
);
CREATE INDEX review_items_open ON automation.review_items (drawn_at DESC, id DESC) WHERE verdict IS NULL;
CREATE INDEX review_items_done ON automation.review_items (drawn_at DESC, id DESC) WHERE verdict IS NOT NULL;

-- For the operators. The note is a person's own text and is not offered; the route of the reviews has it.
CREATE VIEW automation.ops_review_items AS
SELECT i.id::text AS id,
       i.run_id::text AS run_id,
       i.step_path,
       i.candidate_hash,
       i.candidate::text AS candidate,
       i.route,
       i.because,
       i.rate,
       i.drawn_at,
       i.kept_until,
       i.verdict,
       i.reviewer,
       i.at AS reviewed_at,
       r.recipe,
       r.workflow
FROM automation.review_items i JOIN automation.runs r ON r.id = i.run_id
WHERE i.kept_until > now();
