-- Private writer data. Previous Store binaries continue to read and update their existing columns.
-- A missing companion is valid for every existing unit and needs no data rewrite.
ALTER TABLE units ADD COLUMN word_lemma_alignment JSONB;
