-- DX-P2 S2.3, review-197 F6 (contracts §2.5/§2.6; amendment reported): a lineage run records the version hash and the
-- visibility it ran with, so R-1b rebuilds a step at the hash its run was made with — a pack change across a lost
-- `pipeline` DB is still seen and goes through a job — and replays a run the warehouse never recorded (docproc records
-- one only when it loaded output) only when it ran live. Rows written before this have neither: a null hash matches
-- nothing, an empty visibility is not live.

ALTER TABLE lineage_runs ADD COLUMN version_hash TEXT;
ALTER TABLE lineage_runs ADD COLUMN visibility   TEXT NOT NULL DEFAULT '';
