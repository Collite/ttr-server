-- SPDX-License-Identifier: Apache-2.0
-- One call outside any workflow, as a run of one step: `call` performs a modeled operation, `raw` a procedure that no model
-- names. `recipe` keeps the subject, here the operation or the procedure, and `key` its arguments.
ALTER TABLE automation.runs DROP CONSTRAINT runs_kind_check;
ALTER TABLE automation.runs ADD CONSTRAINT runs_kind_check
    CHECK (kind IN ('recipe', 'query', 'perform', 'answer', 'import', 'workflow', 'call', 'raw'));

ALTER TABLE automation.runs DROP CONSTRAINT runs_workflow_complete;
ALTER TABLE automation.runs ADD CONSTRAINT runs_workflow_complete CHECK (
    kind NOT IN ('workflow', 'call', 'raw')
        OR (client IS NOT NULL AND request_id IS NOT NULL AND content_hash IS NOT NULL
            AND key IS NOT NULL AND workflow IS NOT NULL AND deadline IS NOT NULL));

-- What a raw call was asked for, without its request id: its step is performed from this and from no bundle.
ALTER TABLE automation.runs ADD COLUMN raw_call jsonb;
ALTER TABLE automation.runs ADD CONSTRAINT runs_raw_call CHECK ((kind = 'raw') = (raw_call IS NOT NULL));
