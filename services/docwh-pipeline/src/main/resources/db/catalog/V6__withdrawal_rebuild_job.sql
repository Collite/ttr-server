-- The rebuild job a withdrawal prepared for the document's subjects: `JOB_ESTIMATED` when written, approved by a
-- person later. Written once, after the withdrawal is `done`; null when none was prepared (no subjects, the operator
-- opted out, or an open job held one of the subjects' documents). The job lives in the pipeline database: this is its
-- id, not a foreign key. Nullable and read by name, so a release from before this column reads the table as it did.

ALTER TABLE document_withdrawals ADD COLUMN rebuild_job_id TEXT;
