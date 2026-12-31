-- SPDX-License-Identifier: Apache-2.0
-- The results that a client is sent. A row is written in the transaction that seals a run with a callback, one for each such
-- run; a run that was sealed before this version has none. `id` is what the receiver knows a repetition by.
CREATE TABLE automation.outbox (
    id          uuid        PRIMARY KEY DEFAULT gen_random_uuid(),
    run_id      uuid        NOT NULL UNIQUE REFERENCES automation.runs (id),
    client      text        NOT NULL,
    -- As the last attempt was sent; the model says it at each one.
    format      text,
    address     text        NOT NULL,
    correlation text,
    state       text        NOT NULL DEFAULT 'pending' CHECK (state IN ('pending', 'delivered', 'undelivered')),
    attempts    integer     NOT NULL DEFAULT 0,
    -- Attempts in a row that their replica did not survive: with no record, or out of memory. It goes up when an attempt
    -- begins, and back to 0 when it is recorded otherwise. A row that has any is sent alone.
    losses      integer     NOT NULL DEFAULT 0,
    -- When it may be tried again. While a call is out this lies past the call's end.
    next_at     timestamptz NOT NULL,
    last_error  text
);
CREATE INDEX outbox_open ON automation.outbox (state, next_at) WHERE state <> 'delivered';
