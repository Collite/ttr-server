-- SPDX-License-Identifier: Apache-2.0
-- The list of the runs that the engine performs, the newest first, and of those that have not ended. While an index is
-- built nothing can be written to the table.
CREATE INDEX runs_newest ON automation.runs (started_at DESC, id DESC)
    WHERE kind IN ('workflow', 'call', 'raw');
CREATE INDEX runs_open ON automation.runs (started_at DESC, id DESC)
    WHERE kind IN ('workflow', 'call', 'raw') AND sealed_at IS NULL;
