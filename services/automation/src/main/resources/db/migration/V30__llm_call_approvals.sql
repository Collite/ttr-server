-- SPDX-License-Identifier: Apache-2.0
-- An LLM call that a recipe asks is approved on its own fingerprint, as a rule set is.
ALTER TABLE automation.approvals DROP CONSTRAINT approvals_object_kind_check;
ALTER TABLE automation.approvals ADD CONSTRAINT approvals_object_kind_check
    CHECK (object_kind IN
        ('recipe', 'program', 'deployment', 'personal', 'workflow', 'rule_set', 'context', 'llm_call'));
ALTER TABLE automation.approvals DROP CONSTRAINT approvals_kind_check;
ALTER TABLE automation.approvals ADD CONSTRAINT approvals_kind_check
    CHECK (kind IN
        ('recipe', 'values', 'program', 'deployment', 'personal', 'workflow', 'rule_set', 'context', 'llm_call'));
