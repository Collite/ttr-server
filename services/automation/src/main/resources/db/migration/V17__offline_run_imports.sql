ALTER TABLE automation.runs DROP CONSTRAINT runs_kind_check;
ALTER TABLE automation.runs ADD CONSTRAINT runs_kind_check
    CHECK (kind IN ('recipe', 'query', 'perform', 'answer', 'import'));

CREATE TABLE automation.run_import_keys (
    uploader_subject text NOT NULL,
    deployment_identity text NOT NULL,
    external_id text NOT NULL,
    payload_digest text NOT NULL,
    run uuid NOT NULL UNIQUE REFERENCES automation.runs(id) DEFERRABLE INITIALLY DEFERRED,
    PRIMARY KEY (uploader_subject, deployment_identity, external_id)
);
