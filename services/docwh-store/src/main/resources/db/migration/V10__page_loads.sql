-- DX-P2 S2.3, review-197 F13 (contracts §1.5 amendment, reported): `/load/pages` is idempotent by its load key, which
-- docwh-pipeline sets to the compile step (review-197 R4: a step writes its pages once, whatever its attempt). A compile
-- that the store committed and docwh-pipeline did not record (a client timeout after the commit, a catalogue error, a
-- pod death) is redelivered, or retried as its next attempt, and compiles again; its pages are answered from here
-- instead of written twice — no duplicate pages, no duplicate ABOUT/CONTRADICTS edges, no second embed of each. A key
-- that has rows here writes nothing again, whatever the repeat drafts: it calls the LLM again, and a title or a
-- wiki-local entity id it words differently must not become a second page (review-197 R3). `ordinal` is the page's
-- place in the key's first load, the order the repeat answers in.

CREATE TABLE page_loads (
    load_key TEXT    NOT NULL,
    ordinal  INTEGER NOT NULL,
    page_id  BIGINT  NOT NULL REFERENCES pages (id),
    PRIMARY KEY (load_key, ordinal)
);
