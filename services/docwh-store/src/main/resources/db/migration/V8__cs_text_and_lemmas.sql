-- A lemmatized Czech unit is indexed over its text AND its lemmas (review-194 F2, ⚑R194-A). V7 indexed it over its
-- lemmas alone, so once the backfill had run, `/query {text: "prodejně"}` no longer found the unit that holds
-- "prodejně" (V2 indexed the text). Both are 'simple': the text as written, the lemmas already base forms. A query
-- matches either branch (PostgresFullTextAdapter ORs the as-written and the lemma tsqueries).
CREATE OR REPLACE FUNCTION units_tsv_update() RETURNS trigger AS $$
DECLARE
    lang TEXT := NEW.metadata -> 'lang' ->> 'value';
BEGIN
    NEW.content_tsv := CASE
        WHEN lang = 'cs' AND coalesce(NEW.content_lemmas, '') <> ''
            THEN to_tsvector('simple', coalesce(NEW.content_text, '') || ' ' || NEW.content_lemmas)
        WHEN lang = 'en' THEN to_tsvector('english', coalesce(NEW.content_text, ''))
        ELSE to_tsvector('simple', coalesce(NEW.content_text, ''))
    END;
    RETURN NEW;
END
$$ LANGUAGE plpgsql;

-- re-fire the trigger over the Czech units only: the others' rule is unchanged
UPDATE units SET content_text = content_text WHERE metadata -> 'lang' ->> 'value' = 'cs';
