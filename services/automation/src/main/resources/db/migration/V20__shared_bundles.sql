-- SPDX-License-Identifier: Apache-2.0
-- What several processes of the service serve together. A refresh reads the repository once, in the process it reaches,
-- stores the files the bundle is loaded from, and moves the slot; the others load the same files from here.
-- The files of one bundle never change. A bundle recorded before this migration has none and is loaded from git again.
ALTER TABLE automation.bundles ADD COLUMN author text;

CREATE TABLE automation.bundle_files (
    bundle_id text  NOT NULL REFERENCES automation.bundles (id) ON DELETE CASCADE,
    path      text  NOT NULL,
    sha256    text  NOT NULL,
    content   bytea NOT NULL,
    PRIMARY KEY (bundle_id, path)
);

-- `main`, or the branch of a preview. `preview` names who may use a preview, and what allowed it.
CREATE TABLE automation.served_bundles (
    slot      text        PRIMARY KEY,
    bundle_id text        NOT NULL REFERENCES automation.bundles (id),
    since     timestamptz NOT NULL DEFAULT now(),
    preview   jsonb,
    CONSTRAINT served_bundles_preview_check CHECK ((slot = 'main') = (preview IS NULL))
);
