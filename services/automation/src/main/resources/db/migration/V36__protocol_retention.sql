-- SPDX-License-Identifier: Apache-2.0
-- When the run's protocol was deleted, because its time was over. Null while it is there.
ALTER TABLE automation.runs ADD COLUMN protocol_deleted_at timestamptz;

-- The runs whose protocol is still there, the one that ended first in front. While it is built, no run is written. The
-- route rows of an earlier version go with the protocol, so their own index is not asked any more.
CREATE INDEX runs_protocol_due ON automation.runs (ended_at, id)
    WHERE protocol_deleted_at IS NULL AND ended_at IS NOT NULL;
DROP INDEX automation.runs_route_history_expiry;

-- The number of days that protocols are kept, as the replicas have it. One row: a number deletes only after it has stood
-- for a while, so that a wrong one can be put right.
CREATE TABLE automation.protocol_retention (
    one   boolean     PRIMARY KEY DEFAULT true CHECK (one),
    days  bigint      NOT NULL,
    -- Since when it stands. The time in which no replica with this number ran is not counted, so it can move.
    since timestamptz NOT NULL,
    -- When a replica with this number was last there, written once an hour.
    seen  timestamptz NOT NULL
);
