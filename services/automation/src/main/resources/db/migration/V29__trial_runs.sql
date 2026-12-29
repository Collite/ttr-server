-- SPDX-License-Identifier: Apache-2.0
-- A trial is a dry run of a workflow or a recipe on a preview. `slot` is the preview's branch, null for what is served, and
-- the person is the one the preview is of: nobody else reads the run.
ALTER TABLE automation.runs ADD COLUMN slot text;
ALTER TABLE automation.runs ADD COLUMN slot_issuer text;
ALTER TABLE automation.runs ADD COLUMN slot_subject text;
ALTER TABLE automation.runs ADD CONSTRAINT runs_trial CHECK (
    (slot IS NULL AND slot_issuer IS NULL AND slot_subject IS NULL)
        OR (slot IS NOT NULL AND slot_issuer IS NOT NULL AND slot_subject IS NOT NULL
            AND kind = 'workflow' AND dry_run IS TRUE AND callback_address IS NULL));

-- Where the run calls and as whom, as the served bundle had it when the run was admitted. `credential` is the name of one,
-- never its value. A run from before this version has no world here, and is read from its bundle.
ALTER TABLE automation.runs ADD COLUMN world text;
ALTER TABLE automation.runs ADD COLUMN acts_as text;
ALTER TABLE automation.runs ADD COLUMN credential text;
ALTER TABLE automation.runs ADD COLUMN user_gates_writes boolean;
ALTER TABLE automation.runs ADD CONSTRAINT runs_acts_as
    CHECK (world IS NOT NULL OR (slot IS NULL AND acts_as IS NULL AND credential IS NULL));
