-- DX-D122: the held job row orders each one-use authorization with AbortJob.
CREATE TABLE mentor_attempt_permits (
    claim_id        text         NOT NULL,
    job_id          text         NOT NULL REFERENCES reprocessing_jobs(job_id),
    run_id          text         NOT NULL,
    generation      text         NOT NULL,
    ordinal         integer      NOT NULL CHECK (ordinal BETWEEN 1 AND 3),
    wire_sha256     text         NOT NULL CHECK (wire_sha256 ~ '^[0-9a-f]{64}$'),
    expires_at      timestamptz  NOT NULL,
    permitted_at    timestamptz  NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (claim_id, ordinal),
    UNIQUE (job_id, ordinal)
);
