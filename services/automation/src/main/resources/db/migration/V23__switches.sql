-- SPDX-License-Identifier: Apache-2.0

-- What an operator switches while the service runs, for every replica at once. No row means off.
CREATE TABLE automation.switches (
    name   text        PRIMARY KEY,
    value  boolean     NOT NULL,
    reason text,
    set_by text        NOT NULL,
    set_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

-- What is known of a write's sends while it is still "started": {"neverLeft": n, "why": "...", "met": {...}}. The first
-- n sends are known not to have left, "why" says why an earlier one is not confirmed, "met" is what the last one met.
-- NULL says nothing: every send that was counted may have run.
ALTER TABLE automation.effects ADD COLUMN sends jsonb;
