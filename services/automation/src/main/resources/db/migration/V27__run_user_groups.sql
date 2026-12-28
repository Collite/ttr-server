-- SPDX-License-Identifier: Apache-2.0
-- The groups of the user who takes part in a workflow run, as the user's token had them. Null for a run without a user and
-- for one that an older version admitted.
ALTER TABLE automation.runs ADD COLUMN user_groups jsonb;
