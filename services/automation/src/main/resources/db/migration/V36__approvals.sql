-- SPDX-License-Identifier: Apache-2.0
-- What an approval was given on, and how it is taken back. An approval stays with its fingerprint: a new one supersedes
-- nothing any more. Rows that are `superseded` already stay so.

-- The slot whose bundle had the piece: `main` or a preview's branch. Null for an approval of the seeding route, and for one
-- of an earlier version.
ALTER TABLE automation.approvals ADD COLUMN slot text;
-- The checks that it rests on, each with its slot: `[{"id": "…", "slot": "…"}]`. A rule set can rest on those of several
-- recipes; a deployment rests on none.
ALTER TABLE automation.approvals ADD COLUMN checks jsonb NOT NULL DEFAULT '[]'::jsonb;
-- Of an LLM call how it did on each of its golden sets.
ALTER TABLE automation.approvals ADD COLUMN scores jsonb;

ALTER TABLE automation.approvals ADD COLUMN withdrawn_by text;
ALTER TABLE automation.approvals ADD COLUMN withdrawn_at timestamptz;
ALTER TABLE automation.approvals ADD COLUMN withdrawn_note text;
ALTER TABLE automation.approvals DROP CONSTRAINT approvals_status_check;
ALTER TABLE automation.approvals ADD CONSTRAINT approvals_status_check
    CHECK (status IN ('approved', 'rejected', 'superseded', 'withdrawn'));
ALTER TABLE automation.approvals ADD CONSTRAINT approvals_withdrawn CHECK (
    (status = 'withdrawn') = (withdrawn_at IS NOT NULL) AND (withdrawn_at IS NULL) = (withdrawn_by IS NULL));

-- The list, the newest first.
CREATE INDEX approvals_newest ON automation.approvals (at DESC, id DESC);
