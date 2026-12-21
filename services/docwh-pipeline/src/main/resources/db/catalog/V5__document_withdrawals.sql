-- A withdrawn document: one row per document id, all versions at once. The row is written, `pending`, in the same
-- transaction that sets the document's status to `withdrawn`; it turns `done` once the warehouse has removed the
-- document, with the warehouse's counts. A `pending` row is a withdrawal to finish: the same request completes it.
-- The catalogue rows and the staged bytes stay; a withdrawal cannot be undone. `status_before` keeps what the
-- connector had set as each version's status (`{"<version>": "<status>"}`), written once with the row: the
-- catalogue's `documents.status` then says `withdrawn`, and a repeated request leaves this column as it is.

CREATE TABLE document_withdrawals (
    document_id  TEXT        PRIMARY KEY,
    state        TEXT        NOT NULL CHECK (state IN ('pending', 'done')),
    reason       TEXT        NOT NULL CHECK (reason <> ''),
    withdrawn_by TEXT        NOT NULL,
    requested_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    done_at      TIMESTAMPTZ,
    store_counts JSONB,
    status_before JSONB
);
