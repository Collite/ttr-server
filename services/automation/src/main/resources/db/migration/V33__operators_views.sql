-- SPDX-License-Identifier: Apache-2.0
-- What an operator may read, as the package `automation.ops` offers it. A view names each of its columns, so one that a table
-- gets later is not offered by itself. Left out are texts that can hold the customer's data or a secret: a step's error and
-- output, a result, what a decision read beyond its candidate, a credential's name, and what follows a `?` in an address.
-- What lies in a JSON text is null where the text does not have it.
--
-- Each view joins `one_row`: PostgreSQL would let the owner write through a view over one table alone.

-- The key of a refused request, as far as the piece asked for declares it.
ALTER TABLE automation.admission_refusals ADD COLUMN key jsonb;

-- A row for each verdict, wherever its values are kept: null where they are in the model's own table.
ALTER TABLE automation.verdict_rows ALTER COLUMN "values" DROP NOT NULL;

CREATE VIEW automation.ops_runs AS
SELECT r.id::text AS id,
       r.kind,
       r.recipe,
       r.program,
       r.deployment,
       r.status,
       r.governance,
       r.dry_run,
       r.as_of,
       r.started_at,
       r.ended_at,
       r.engine_instance_id,
       r.business_key,
       r.engine_task_id,
       r.engine_deployment_id,
       r.asserted_person,
       r.person_verified,
       r.client,
       r.request_id,
       r.content_hash,
       r.key::text AS request_key,
       r.workflow,
       r.workflow_fp,
       r.bundle_id,
       r.service_version,
       r.mode,
       r.identity,
       r.caller_principal,
       r.caller_roles::text AS caller_roles,
       r.user_principal,
       r.user_roles::text AS user_roles,
       r.deadline,
       r.origin,
       split_part(r.callback_address, '?', 1) AS callback_address,
       r.callback_correlation,
       r.cancel_requested_at,
       r.cancel_by,
       r.partial,
       r.sealed_at,
       r.slot,
       r.result -> 'failure' ->> 'step' AS failure_step,
       r.result -> 'failure' ->> 'kind' AS failure_kind
FROM automation.runs r CROSS JOIN (SELECT 1) one_row;

-- A row for each field of a run's key.
CREATE VIEW automation.ops_run_keys AS
SELECT r.id::text AS run_id,
       f.key AS field_name,
       f.value AS field_value,
       r.kind,
       r.workflow,
       r.status,
       r.partial,
       r.dry_run,
       r.started_at,
       r.sealed_at,
       r.origin,
       r.slot
FROM automation.runs r
CROSS JOIN LATERAL jsonb_each_text(CASE WHEN jsonb_typeof(r.key) = 'object' THEN r.key ELSE '{}' END) f;

-- Every step of the journal.
CREATE VIEW automation.ops_steps AS
SELECT e.run_id::text AS run_id,
       e.step_path,
       e.kind,
       e.operation,
       e.write AS writes,
       e.retryable,
       e.state,
       e.held_by,
       e.attempt,
       e.outcome,
       e.effect,
       e.effect_detail ->> 'why' AS why,
       e.failure_kind,
       e.failure_code,
       e.started_at,
       e.finished_at,
       e.delivered_at,
       r.kind AS run_kind,
       r.workflow,
       r.origin,
       r.key::text AS request_key,
       r.dry_run,
       r.slot
FROM automation.effects e JOIN automation.runs r ON r.id = e.run_id;

-- The writes among them.
CREATE VIEW automation.ops_effects AS
SELECT e.run_id::text AS run_id,
       e.step_path,
       e.kind,
       e.operation,
       e.state,
       e.held_by,
       e.attempt,
       e.effect,
       e.effect_detail ->> 'why' AS why,
       e.failure_kind,
       e.failure_code,
       e.started_at,
       e.finished_at,
       r.started_at AS run_started_at,
       r.kind AS run_kind,
       r.workflow,
       r.origin,
       r.key::text AS request_key,
       r.dry_run,
       r.slot
FROM automation.effects e JOIN automation.runs r ON r.id = e.run_id
WHERE e.write;

CREATE VIEW automation.ops_decisions AS
SELECT v.run_id::text AS run_id,
       v.step_path,
       v.candidate_hash,
       v.ordinal,
       v.candidate::text AS candidate,
       v.route,
       v.because,
       v.refused ->> 'reason' AS refused_reason,
       r.kind AS run_kind,
       r.workflow,
       r.started_at,
       r.dry_run,
       r.slot
FROM automation.verdict_rows v JOIN automation.runs r ON r.id = v.run_id;

CREATE VIEW automation.ops_callbacks AS
SELECT o.id::text AS id,
       o.run_id::text AS run_id,
       o.client,
       o.format,
       split_part(o.address, '?', 1) AS address,
       o.correlation,
       o.state,
       o.attempts,
       o.losses,
       o.next_at,
       o.last_error,
       r.workflow,
       r.sealed_at
FROM automation.outbox o JOIN automation.runs r ON r.id = o.run_id;

CREATE VIEW automation.ops_admission_refusals AS
SELECT a.id,
       a.at AS refused_at,
       a.client,
       a.principal,
       a.request_id,
       a.workflow,
       a.code,
       a.key::text AS request_key
FROM automation.admission_refusals a CROSS JOIN (SELECT 1) one_row;

-- For the operator's lists. While one is built, no run is written.
-- A list over all workflows uses the first one too: PostgreSQL 18 can skip its first column.
CREATE INDEX runs_workflow_started ON automation.runs (workflow, started_at) WHERE workflow IS NOT NULL;
CREATE INDEX runs_origin_started ON automation.runs (origin, started_at) WHERE origin IS NOT NULL;
CREATE INDEX runs_unsealed_deadline ON automation.runs (deadline) WHERE sealed_at IS NULL AND deadline IS NOT NULL;
CREATE INDEX effects_to_look_at ON automation.effects (effect, started_at)
    WHERE effect IN ('done_not_confirmed', 'needs_approval');
