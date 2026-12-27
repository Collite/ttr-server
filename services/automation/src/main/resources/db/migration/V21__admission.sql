-- SPDX-License-Identifier: Apache-2.0
-- A request that is refused makes no run. For a caller whose token verified the refusal is kept here, as long as the
-- protocols are; insert-only. What could not be read of the request is null.
CREATE TABLE automation.admission_refusals (
    id         bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    at         timestamptz NOT NULL DEFAULT clock_timestamp(),
    client     text,
    principal  text        NOT NULL,
    request_id text,
    workflow   text,
    code       text        NOT NULL
);
CREATE INDEX admission_refusals_at ON automation.admission_refusals (at);

-- The pieces that are approved each on its own fingerprint. Rows of the kind `program` stay; no new one is written.
ALTER TABLE automation.approvals DROP CONSTRAINT approvals_object_kind_check;
ALTER TABLE automation.approvals ADD CONSTRAINT approvals_object_kind_check
    CHECK (object_kind IN ('recipe', 'program', 'deployment', 'personal', 'workflow', 'rule_set', 'context'));
ALTER TABLE automation.approvals DROP CONSTRAINT approvals_kind_check;
ALTER TABLE automation.approvals ADD CONSTRAINT approvals_kind_check
    CHECK (kind IN ('recipe', 'values', 'program', 'deployment', 'personal', 'workflow', 'rule_set', 'context'));
