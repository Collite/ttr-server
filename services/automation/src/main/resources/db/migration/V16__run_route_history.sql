-- D-280: a successful decision and its complete route projection commit together.
-- NULL denotes a run for which history was never captured. Payloads are UTF-8 JSON text to preserve
-- the exact wire scalars (including escaped NUL, which PostgreSQL jsonb does not support).
ALTER TABLE automation.runs ADD COLUMN route_history text CHECK (route_history IN ('available', 'expired', 'suppressed'));
CREATE INDEX runs_route_history_expiry ON automation.runs (ended_at, id)
    WHERE route_history = 'available' AND ended_at IS NOT NULL;

CREATE TABLE automation.run_route_rows (
    run uuid NOT NULL REFERENCES automation.runs (id) ON DELETE CASCADE,
    route text NOT NULL,
    ordinal integer NOT NULL CHECK (ordinal >= 0),
    payload text NOT NULL,
    PRIMARY KEY (run, route, ordinal)
);
