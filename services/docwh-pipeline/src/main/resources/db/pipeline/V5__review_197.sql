-- DX-P2 S2.3, review-197's fixes (contracts §2.4, §2.6; amendments reported):
--  - affected_sets.subject_id: a job's subject — the generation's candidate subject plan, promoted with the job
--    (F4); its document_id is the subject scope `subject:<id>`, so it keeps the table's key;
--  - reprocessing_jobs.detail: why a job is where it is (a subject held back, nothing left to promote);
--  - changes.roots (below);
--  - steps.errors: the tick's consecutive failures to decide or dispatch a step, bounded by max-deliveries (N5).

ALTER TABLE affected_sets ADD COLUMN subject_id TEXT NOT NULL DEFAULT '';
ALTER TABLE reprocessing_jobs ADD COLUMN detail TEXT;
-- changes.roots: the changed families as `family@hash/visibility` keys — one change per boot over all of them (F7),
-- and an aborted change's roots are not detected again (F8).
ALTER TABLE changes ADD COLUMN roots TEXT[] NOT NULL DEFAULT '{}';
ALTER TABLE steps ADD COLUMN errors INTEGER NOT NULL DEFAULT 0;
