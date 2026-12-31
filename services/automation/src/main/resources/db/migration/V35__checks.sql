-- SPDX-License-Identifier: Apache-2.0
-- A check of golden cases: what was asked for, the pieces it is about, and an item for each case and each golden set. The
-- check with its pieces and their verdicts stays, for an approval points to it; the runs of its cases go.

-- A case is a run of kind `check`. `as_of` is the time that the case says, which the rules read; `started_at` is the
-- real one.
ALTER TABLE automation.runs DROP CONSTRAINT runs_kind_check;
ALTER TABLE automation.runs ADD CONSTRAINT runs_kind_check
    CHECK (kind IN ('recipe', 'query', 'perform', 'answer', 'import', 'workflow', 'call', 'raw', 'check'));

-- Nothing leaves the service for it: it is dry, it tells nobody, and it has no credential. It is no client's request and no
-- trial. Its world is a name that no installation has.
ALTER TABLE automation.runs ADD CONSTRAINT runs_check CHECK (
    kind <> 'check'
        OR (as_of IS NOT NULL AND workflow IS NOT NULL AND key IS NOT NULL AND deadline IS NOT NULL
            AND world IS NOT NULL AND dry_run
            AND client IS NULL AND request_id IS NULL AND caller_subject IS NULL AND slot IS NULL
            AND callback_address IS NULL AND credential IS NULL));

CREATE TABLE automation.checks (
    id               uuid        PRIMARY KEY,
    -- The branch, `main` or a preview's, and of a preview the person it is of, who may read the check.
    slot             text        NOT NULL,
    slot_issuer      text,
    slot_subject     text,
    -- The bundle that the slot had then. A refresh changes nothing for the check.
    bundle_id        text        NOT NULL,
    -- The pieces as they were named, in one order; null when the check was to find them itself.
    asked            jsonb,
    -- The pieces that it was to find itself and that the service does not read, each `recipe:still_blocked`. The kind can be
    -- one that is not known here.
    unread           jsonb       NOT NULL DEFAULT '[]'::jsonb,
    caller_principal text        NOT NULL,
    caller_roles     jsonb       NOT NULL,
    state            text        NOT NULL DEFAULT 'running' CHECK (state IN ('running', 'done')),
    started_at       timestamptz NOT NULL DEFAULT clock_timestamp(),
    ended_at         timestamptz,
    CHECK ((slot_issuer IS NULL) = (slot_subject IS NULL)),
    CHECK ((state = 'done') = (ended_at IS NOT NULL))
);
-- One at a time for a slot.
CREATE UNIQUE INDEX checks_running ON automation.checks (slot) WHERE state = 'running';

-- What the check is about. Two LLM calls can have one name, in two packages.
CREATE TABLE automation.check_pieces (
    check_id    uuid    NOT NULL REFERENCES automation.checks (id),
    kind        text    NOT NULL CHECK (kind IN ('recipe', 'workflow', 'llm_call')),
    name        text    NOT NULL,
    fingerprint text    NOT NULL,
    -- False for a piece without a case of its own, or without a golden set.
    has_cases   boolean NOT NULL,
    -- The other pieces of the bundle that use it, to any depth, and have cases: `["workflow:decide_line"]`. Some of them need
    -- not be in this check.
    used_by     jsonb   NOT NULL DEFAULT '[]'::jsonb,
    -- Written when the check ends, from its cases and those of the pieces that use it. Null when they do not decide it: one
    -- has neither passed nor failed, or was not in this check.
    passed      boolean,
    PRIMARY KEY (check_id, kind, name, fingerprint)
);
-- An approval asks for the last check that decided a fingerprint.
CREATE INDEX check_pieces_decided ON automation.check_pieces (kind, name, fingerprint) WHERE passed IS NOT NULL;

CREATE TABLE automation.check_items (
    check_id    uuid    NOT NULL REFERENCES automation.checks (id),
    -- The order in which the check answers.
    seq         integer NOT NULL,
    -- A case is a run of the engine, which goes on with another replica by itself. A golden set is measured by one replica,
    -- from the beginning again when that one is gone.
    kind        text    NOT NULL CHECK (kind IN ('case', 'golden_set')),
    piece_kind  text    NOT NULL,
    piece       text    NOT NULL,
    fingerprint text    NOT NULL,
    -- Null for a golden set, and for a file that cannot be read.
    case_name   text,
    -- The bundle's file it stands in, by its path and its checksum.
    file        text    NOT NULL,
    sha256      text    NOT NULL,
    -- Of a golden set: the checksum of the schema that is sent.
    form        text,
    state       text    NOT NULL DEFAULT 'waiting' CHECK (state IN ('waiting', 'running', 'done')),
    -- Of a set how often it was begun, of a case how often the service failed to start or to judge it.
    attempts    integer NOT NULL DEFAULT 0,
    -- Until when a replica holds a golden set.
    lease       timestamptz,
    run_id      uuid    UNIQUE REFERENCES automation.runs (id) ON DELETE SET NULL,
    -- Null at the end when something else than the piece ended it; `reason` says what. A measured set has passed.
    passed      boolean,
    reason      text,
    -- What stays: the reads found by their columns, or a score and what it is a score of.
    outcome     jsonb,
    -- What goes with the protocols: how a result differs, or which cases of a set were wrong.
    detail      jsonb,
    PRIMARY KEY (check_id, seq),
    FOREIGN KEY (check_id, piece_kind, piece, fingerprint)
        REFERENCES automation.check_pieces (check_id, kind, name, fingerprint),
    CHECK (kind = 'case' OR (run_id IS NULL AND case_name IS NULL)),
    CHECK (kind = 'golden_set' OR (form IS NULL AND lease IS NULL)),
    CHECK (lease IS NULL OR state = 'running'),
    CHECK (state = 'done' OR (passed IS NULL AND reason IS NULL AND outcome IS NULL AND detail IS NULL)),
    CHECK (state <> 'done' OR passed IS NOT NULL OR reason IS NOT NULL)
);
CREATE INDEX check_items_open ON automation.check_items (check_id, seq) WHERE state <> 'done';
