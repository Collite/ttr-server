# query-mcp error codes

The codes [query-mcp](units/query-mcp.md) returns in its structured envelope. Two channels carry them:

- `messages[].code`: outcomes of the current call, raised by query-mcp itself or passed on from an upstream.
- `pipelineWarnings[].code`: non-fatal warnings the request collected on `PipelineContext.warnings` as it went
  through translate, validate, dispatch and a worker.

Clients must tolerate **unknown codes** in both channels: new codes ship independently of clients.

## `messages` codes

### Tool-side validation

Raised by query-mcp before any upstream call.

| Code | Tool | Meaning |
|---|---|---|
| `missing_required_field` | query, compile | a required input is missing or blank |
| `missing_user_identity` | query, compile | identity is required and none resolved, or a signed token has no subject |
| `invalid_token` | query, compile | the bearer did not verify (the HTTP layer also answers 401) |
| `identity_conflict` | query, compile | a bearer and a `user_id` (argument or `X-User-Id`) name different callers |
| `scoped_world_required` | query, compile | a scoped instance was called without its world |
| `unknown_source_language` | query, compile | `source_language` is not `sql`, `transdsl`, `dfdsl` or `rel_node` |
| `unknown_target_dialect` | compile | `target_dialect` is not `mssql`, `postgresql` or `mysql_mariadb` |
| `unknown_source_schema` | compile | `source_schema` is not `er`, `db` or `obj` |
| `row_limit_out_of_range` | query | `row_limit` is not in `[1, row-limit-max]` |
| `invalid_regex` | query | a `hide_columns_matching` pattern does not compile |
| `row_writes_not_at_edge` | query, compile | a row-write plan was sent to the MCP door; row writes come only from a service writer |
| `procedure_not_at_edge` | query, compile | a stored procedure call was sent to the MCP door; calls come only from a service, to query directly |
| `permission_denied` | compile | `apply_security=false` from a caller without the admin role |
| `format_failed` | query | the formatter failed while encoding the result |
| `partial_results_truncated` | query | the first result batch was not the last; query-mcp uses the first batch only and sets `truncated: true` |

### Upstream and transport

| Code | Meaning |
|---|---|
| `upstream_unreachable` | gRPC `UNAVAILABLE` or `DEADLINE_EXCEEDED` from query |
| `upstream_failed` | any other gRPC failure from query not mapped below |
| `translator_unreachable` | gRPC `UNAVAILABLE` or `DEADLINE_EXCEEDED` from translate |
| `validator_unreachable` | gRPC `UNAVAILABLE` or `DEADLINE_EXCEEDED` from validate |
| `parameter_unbound` | query refused a named plan parameter without a value, or translate's `parameter_unknown` on execution. Bind the bare name; omitted optional parameters need explicit NULL. |
| `translator_rejected` | translate returned an ERROR (parse or unparse failure), except the missing binding mapped to `parameter_unbound` |
| `saved_query_not_parsed` | `compile` only (`query` reports it as `translator_rejected` with the same text): the question reads an entity over a stored query that has no plan. Metadata has not parsed it yet (ask again in a moment) or could not parse it |
| `join_unconditioned` | `compile` only (`query` reports it as `translator_rejected` with the same text): a `JOIN` with no `ON` that neither the model nor a table foreign key can condition would be a Cartesian product, so translate refuses it. A comma list or a `CROSS JOIN` is only warned. |
| `schema_mixed` | `compile` only (`query` reports it as `translator_rejected` with the same text): a question in `transdsl` or `dfdsl` that is stated on tables, or without a `source_schema`, reads the entities that the text names. State `source_schema` `er`. Or it reads a stored query in one of these languages that reads the one that the text names: write the first one in SQL |
| `validator_rejected` | validate rejected the plan (an ERROR, or no plan). Its ERRORs come first, so `messages[0].code` is the reason: `access_denied` (a row policy applies to the caller and cannot be enforced; the following messages name why: `policy_unresolvable_attribute`, `policy_restricted_write`, `policy_evaluation_failed`), `column_denied`, `name_not_plain` (a collation, a type or a table hint is no plain name), or `unknown_table`, `relation_undecided` or `plan_part_unknown` (see [the names in a rule](units/validate.md#the-names-in-a-rule)). |
| `cancelled` | the gRPC call was cancelled |
| `invalid_argument` | gRPC `INVALID_ARGUMENT` from an upstream |
| `pipeline_failed` | an error batch from query with no code of its own |

An error batch from query keeps query's own code, for example `unknown_world`, `world_unspecified`,
`out-of-scope-read` or `row_writes_principal`.

### Workspaces and the Polars worker

For a `query` whose plan reads a session workspace or runs on [worker-polars](units/worker-polars.md):

| Code | Origin | Meaning |
|---|---|---|
| `workspace_requires_session` | dispatch, worker | the plan reads a workspace but `session_id` is empty |
| `workspace_not_found` | worker | the workspace is not in this session's store |
| `workspace_cap_exceeded` | worker | `assign_to_workspace` would breach a cap (per session, per DataFrame or per pod) |
| `workspace_put_failed` | worker | storing the workspace failed for another reason |
| `unsupported_table_scan` | worker | a table scan reached the Polars worker |
| `unsupported_expression` | worker | an expression operator outside the supported set |
| `unsupported_node` | worker | a plan node the converter does not implement |
| `polars_execution_failed` | worker | Polars raised during `collect()` |
| `no_stateful_worker_available` | dispatch | the plan reads a workspace but no healthy worker supports stateful sessions |

## `pipelineWarnings` codes

Each warning becomes a JSON entry with `code`, `severity`, `text`, `sourceService` and `metadata`. The `Warning` proto
has no severity; query-mcp derives it from a table of known codes and uses `warn` for any other code.

### validate (`sourceService = "validator"`)

| Code | Severity | Meaning |
|---|---|---|
| `security_predicate_applied` | info | a row-level filter was wrapped around a table scan (one per table and rule) |
| `model_version_mismatch_minor` | warn | the plan was compiled against another model version than metadata serves |
| `model_version_missing` | warn | the request carried no model version |
| `security_bypass_denied` | warn | a caller without the admin role asked for `apply_security=false`; security stays on |
| `llm_guard_skeleton` | warn | the LLM guard is on but no gateway is configured, so no review ran |
| `security_skipped_for_workspace` | info | the plan reads a session workspace; security was applied when the workspace was made and is not applied again to it. Every other table the plan reads is filtered as usual. |

### translate

| Code | Severity | Meaning |
|---|---|---|
| `JOIN_NO_RELATION` | warn | the model declares no relation between the two sides named in the text; the join stayed a Cartesian product. Write the `ON`. |
| `JOIN_AMBIGUOUS_RELATIONS` | warn | more than one relation could join the sides, or an entity occurs twice; translate does not guess. Write the `ON`. |
| `JOIN_KEY_NAME_COLLISION` | warn | the join key exists on more than one entity of one side. Write the `ON`. |
| other stage warnings | warn | future codes arrive here without client changes |

The `JOIN_*` warnings come from a comma list or a `CROSS JOIN`; a bare `JOIN` that would stay a Cartesian product is
refused instead (`join_unconditioned`). `query` carries them in `pipelineWarnings`; `compile` carries them in
`messages` with severity `warn`, beside `ok: true`. Translate's INFO `JOIN_RELATION_WITHOUT_PAIRS` (a relation with no
join pairs, conditioned from its foreign key) is not passed on.

### dispatch (`sourceService = "dispatch"`)

| Code | Severity | Meaning |
|---|---|---|
| `connection_id_overrides_derived` | warn | the caller's connection (from its world) differs from the one derived from the tables |
| `sticky_session_match` | info | a pinned worker was found for the session |
| `routing_decision` | info | which worker was chosen, on which connection |
| `sticky_failover` | warn | the pinned worker was gone and the session moved (only with `DISPATCH_STICKY_ALLOW_FAILOVER=true`; otherwise the call fails `session_lost`) |

### SQL workers (`sourceService = "workers/mssql"`, `"workers/postgres"`)

| Code | Severity | Meaning |
|---|---|---|
| `blob_too_large` | warn | a row was rejected because a binary or text cell exceeded 8 MiB |
| `unsupported_type_as_binary` | warn | a column was emitted as Arrow Binary because its native type is not in the type map |

## Forward compatibility

Clients must:

- treat unknown `messages[].code` and `pipelineWarnings[].code` values as opaque strings: show and log them, but do not
  branch on them;
- treat an unknown `severity` as `warn`;
- tolerate empty `metadata` maps; new codes may add fields there without changing the envelope.
