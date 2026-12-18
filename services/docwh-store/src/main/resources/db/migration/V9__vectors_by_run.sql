-- DX-P2 S2.3, review-197 F3 (⚑R197-B: key vectors by run; contracts §1.5 amendment, reported). A vector belongs to the
-- run that embedded it, as an annotation does: `run_id` joins the key, so a CANDIDATE embed run's vector for a node
-- the live plane holds is a second row beside the ACTIVE one — retrieval's ACTIVE join picks the live one — instead
-- of taking it over (R-5: never overwrite). A redelivery of one run still upserts its own row. After a promotion the
-- old run is SUPERSEDED and its vectors fall out of the join; they stay stored until the artefact sweep (a carry).
-- run_id is NOT NULL since V5 (whose backfill gave every row its chunk's run), so every existing row keeps its key.

ALTER TABLE doc_vectors DROP CONSTRAINT IF EXISTS doc_vectors_pkey;
ALTER TABLE doc_vectors ADD PRIMARY KEY (node_kind, node_id, model_id, model_version, run_id);
