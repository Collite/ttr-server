-- DX-P2 S2.2 T2 — the completions queue. The work queues (work_<family>, work_<family>_hi) are created at boot from
-- the loaded pack's graphs (Pgmq.ensureQueue, idempotent): a pack change needs no migration.
SELECT pgmq.create('done');
