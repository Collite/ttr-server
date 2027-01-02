# validate

The validator of the [governed query path](../../overview/query-path.md): the one mandatory checkpoint between what the
caller asked for and what runs against data. It receives a physical plan from query and returns the augmented plan
plus the list of security rules it applied (`SecurityRuleApplied`), which the execution receipt carries.

- **Security.** Row-level policies wrap each matching table scan in a filter; [column rules](#column-rules) reject
  (`deny`) or give out another value (`mask`). A policy that applies to a caller and cannot be enforced for it refuses the plan (`access_denied`, then the
  reason) instead of running without the predicate.
- **Plain names.** A collation, a type or a table hint in a question has to be a plain name, otherwise the plan is
  refused (`name_not_plain`): a collation of letters, digits and `_` (more signs follow in a later version); in
  `CONVERT` and `TRY_CONVERT` one of SQL Server's own types, with at most two numbers or `MAX` in brackets (write
  `float` for `double precision`), and as the style a written number; one of SQL Server's own table hints, with names or
  numbers as options and no comment. Put an index name with signs other than A to Z, digits and `_` in brackets,
  `INDEX([IX_ZÁKAZNÍK])`, and a comma between two hints when one of them has options.
- **Row cap.** A limit on every answer, see [Row caps](#row-caps).
- **Strict coercion** (request option `strict_coercion`): rejects implicit type widening the database would do
  silently (`strict_coercion_rejected`).
- **LLM guard** (opt-in): an LLM review of the validated plan through the [llm-gateway](llm-gateway.md), failing closed
  or open by configuration. Off by default; no LLM is on the path unless an operator turns this on. A plan
  that writes rows which stand in the plan itself (a row write, a procedure call's arguments, a store over literal
  rows) is never sent to the model: it passes this step with the warning `llm_guard_not_applicable`. A store whose
  rows come from a read is reviewed.
- **Admin bypass.** `apply_security = false` is honoured only when the caller holds the configured admin role;
  otherwise security stays on with a `security_bypass_denied` warning.

## Interfaces

| Interface | Port | Notes |
|---|---|---|
| HTTP | 7285 (`VALIDATE_SERVER_PORT`) | probes |
| gRPC | 7286 (`VALIDATE_SERVER_GRPC_PORT`) | `org.tatrman.validate.v1.ValidateService` (`Validate`), see [gRPC services](../apis.md#grpc-services) |

`org.tatrman.security.v1` is a data contract only (the policy engine's request, predicate and column-rule messages);
policies are evaluated in process. Validate reads metadata's model version on every call, and where a rule on tables is
loaded the model's names too (metadata sends them again only when the model has changed): a plan compiled against
another version gets `model_version_mismatch_minor`, one with no version `model_version_missing`, and an unreachable
metadata fails the call with gRPC `UNAVAILABLE`. Image `ghcr.io/collite/validate`; Helm value key `validate`.

**Roles.** Validate reads roles from `PipelineContext.auth_roles`, which the door filled from the caller's verified
token (`realm_access.roles`). It does not parse or verify the bearer itself. With `VALIDATE_ROLE_SOURCE=whois` it also
expands those roles through the [identity](identity.md) service, keyed by the trusted `user_id`; identity never asserts
who the caller is.

**Policies.** The default set is HOCON in
[`policies/policies.conf`](https://github.com/Collite/ttr-server/blob/master/services/validate/src/main/resources/policies/policies.conf)
(`validate.policies = [...]`): each policy has an `id`, optional `roles` and `exempt-roles` gates, an optional
`subject-attribute`, a `match` (`namespace`, `exact` or `all`), a `predicate` whose values come from literals or caller
attributes (`roles`, `tenant_id`, `user_id`), and optional `column-rules`. To replace the set without a rebuild, mount a
HOCON file and point `VALIDATE_POLICIES_FILE` at it; its `validate.policies` replaces the built-in set.

### The names in a rule

`translate` writes the model's own name of a table into a plan. `validate` compares its rules with that name, and refuses
a relation that it cannot place in the model when a rule is loaded. The plan it answers with has the names it compared.

- **Letter case does not count,** neither in a rule's schema, table and column nor in a plan.
- **`exact` names schema code, schema and table** (`db.sales.orders`). A rule cannot name a package: it covers the
  table of that name in every one.
- **A relation the model gives no schema** (an entity without a binding) is covered by `all`, and by `exact` with the
  schema left empty (`db..note`). For a caller under a rule that names a schema it is refused with `relation_undecided`,
  because nobody can say yet whether it will be in that schema. An exempt role uses it.
- **A name that the model has in two schemas:** a caller under a rule that covers one of the two relations is refused the
  other with `relation_undecided`, because the relation's schema is decided later. An exempt role uses both. This holds
  also for a table that has the name of a relation without a schema. Not covered is a table that only the database has,
  unless an `exact` rule names it.
- **A rule on a schema also takes into account which schema of the database the model binds**
  (`db-schema` under `[schemas.<name>]` in `modeler.toml`). See
  [The schema of a rule in the database](#the-schema-of-a-rule-in-the-database).
- **`only-by-name = true` in the `match` of a rule on a schema** is the estate's word that none of its connections opens in
  that schema, by its `default-schema` or by the `search_path` of its login. Then the two cases above go on under this rule:
  the relation without a schema, and the same name in another schema. The tables of the schema itself stay covered.
  See [A schema in which no connection opens](#a-schema-in-which-no-connection-opens).
- **A view is a relation of its own.** A rule on a table does not cover the views over it: the author of a rule that
  closes a table names its views too.
- **A rule on an entity does not cover its table.** A rule that closes the data names the table. A rule on a column of an
  entity does not hold either in another entity that is made from it.
- **At each new model the log names a rule that fits no relation of it,** a rule that covers a name which a relation in
  another schema has too, a relation of another schema that leads to the schema of a rule, and a rule on a schema that is
  not bound while others are.

`translate` takes a new model with the next question, as `validate` does: a change of the model needs no restart of either. The answer
names the model that the plan was checked with, in `checked_model`, and the SQL is written from that one. The field is empty when
no rule on tables is loaded, when an administrator has switched security off, and when the plan calls a procedure. Run
`validate` and `translate` of one release. More in [translate](translate.md#a-new-model).

| Code | Meaning |
|---|---|
| `unknown_table` | a rule on tables is loaded, and the name is not that of exactly one relation of the model. Without such a rule it is a warning, and the plan goes on |
| `relation_undecided` | the caller is under a rule that may cover the relation or not: the model gives it no schema, has its name in another schema too, or leads its schema to the rule's in the database. It is no missing right on the relation |
| `plan_part_unknown` | the caller is under a rule on tables, and the plan has a part that this `validate` does not know: a newer `translate` made it. Update `validate` to its release. **Or a column of the table or entity is masked, and its scan names no columns:** a plan made by hand has to name them, and for a question in TransDSL or DataFrame DSL `translate` is too old: update it, or ask in SQL |

Where a rule on tables is loaded and metadata does not give the model, the call fails with gRPC `UNAVAILABLE`, as it does
without the model's version. That says nothing about the caller's rights.

### Column rules

```hocon
column-rules = [
  { column = "amount", action = "mask", mask-value { kind = "literal", value = 0, literal-type = "int" } }
  { column = "note", action = "mask" }
]
```

**`mask` gives out the rule's value in place of the column, where the table is read.** The whole question goes by that
value: the answer, and also every filter, join, sort, group and aggregate.

- **What a caller under the rule sees:** a sort by the column gives no order, a group by it gives one group, and a join by it
  finds the rows whose other side has the rule's value. Where a relation names no attributes, a masked key gives no condition:
  `join` is refused with `join_unconditioned`, and a comma gives every pair. Another table with a column of that name is not masked.
- **What an entity leaves out goes by the value too.** With a rule on the table's column, a filter in the entity's binding or in
  its stored query reads the rule's value. Such an entity can be empty, or show rows that it leaves out otherwise.
- **The rule's own `predicate` reads the stored value.** So one rule can leave out rows by a column and mask it for the rest.
- **Without a `mask-value` the value is NULL,** in the type of the column. The NULL of a date or a time has no type, and neither
  has that of an attribute whose entity is made from a stored query: the database can refuse a question that computes with it, as
  PostgreSQL does with a `sum`. With `OVER` it refuses a `sum` or an `avg` of every NULL of a mask, also in place of a number.
  With a `mask-value` all of them go on.
- **The value goes out as the rule writes it.** Write it in the type of the column. In quotes it is a text, whatever
  `literal-type` says. A text in place of a number is shown, and a sum or a `UNION` over it is refused.
- **SQL Server takes no constant in a `GROUP BY` or an `ORDER BY`:** it refuses a question that groups or sorts by a masked
  column, also in a window. In the `ORDER BY` of the whole question it can read a whole number from 1 on as the place of a column
  in the answer, and then it sorts by that one.

**`deny` closes the table.** A plan names every column of a table that it reads. So each question on the table is refused with
`column_denied`, also one that does not ask for the column. To leave the other columns open, use `mask`.

**A rule on a column of an entity is about the questions that name this entity.** It does not hold for its table, and not in
another entity that is made from it by a stored query. A rule on rows of the entity does hold there (for a question in TransDSL or in
the DataFrame DSL with a `translate` after 0.12.0), but not for the table. A rule on the table, on its rows or on a column, holds for every question that reads the table,
also through an entity in which the column has another name.

**Update `validate` before `translate`, or both together,** where a rule on tables is loaded. A plan can have a part that an older
`validate` does not know. A caller under a rule is refused such a plan with `plan_part_unknown`.

### The schema of a rule in the database

A rule names a schema of the model. In the database that is the rule's own name, and every schema that the model binds a
table of the rule's schema to. **A relation of another schema that leads to one of these is refused** to a caller under the
rule, with `relation_undecided`, read and written, whether or not the rule's schema has a table of that name. An exempt role
uses it.

- **What a relation leads to:** the schema that its own is bound to; without a binding, the one of its schema's name.
  Of two schemas whose names differ in letter case alone, the binding of one counts for both.
- **A view counts by the name of its schema,** also where that is bound: the model does not say more of a view.
- **Letter case does not count, and the database is not compared:** a table in a schema of the same name in another database
  is refused too.
- **The rule's predicate is not put on the other table,** and an `exact` rule goes by the name of its table, as before.
- **Bind the schema of a rule where the model binds others.** Without that `validate` does not know where the rule's tables
  are, and sees a table that another schema leads there only when that schema of the database has the rule's name. The log names
  such a rule at each new model.
- **On PostgreSQL bind every schema of the model:** a table whose schema is not bound is read where the connection opens, and
  `validate` does not know where that is. A view of the model (`def view`) is always read where the connection opens. Update
  `translate`, `metadata` and `validate` together.

### A schema in which no connection opens

```hocon
match { type = "namespace", schema = "db", namespace = "jobs", only-by-name = true }
```

Nothing checks the word against the connections: `validate` does not know them. **Before you set it, look at every connection
of the estate,** at its `default-schema` and at the `search_path` of its login. PostgreSQL's default is `"$user", public`, so a
login that has the schema's name opens in it. Where the model binds the rule's schema to another name, the word is about both:
no `default-schema` may be the model's name or the database's, and no `search_path` may hold the database's. Where a connection
opens in the schema, a relation without a schema is read there, and the rule does not stop it.

- **Not for a schema of the estate's own data.** A connection opens there, today or with the next one that is added.
- **A relation that leads there from another schema of the model stays refused,** as [without the word](#the-schema-of-a-rule-in-the-database).
  So does a relation without a schema that has the name of such a one, for the connection may open in the schema of that one.
- **It holds for its own rule.** Another rule on the same schema without the word refuses as before, and so does an `exact` rule
  on the same name.
- **It stands on `type = "namespace"` with `schema = "db"` alone,** as `true` or `false` without quotes. Anywhere else, or with
  another value, the service does not start and names the rule.
- **`validate` 0.11.42 and before ignore the word:** they refuse as without it.

### Procedures

A stored procedure is executed only by a caller whom a rule names. The rule stands in the same list as the row policies
and grants, where they narrow:

```hocon
{ id = "may_release", roles = ["order-releaser"]
  match { type = "procedure", connection = "shop", name = "sales.release_order" } }
```

- **No rule = denied**, also for the administrator's role, and `apply_security = false` does not change that. A denial is
  gRPC `PERMISSION_DENIED` with the reason.
- `connection` and `name` (`schema.name`, two parts) are compared exactly, in the database's own letter case. A caller
  needs one of the `roles`.
- A rule with a `predicate`, `column-rules` or any other key fails the start: it could not narrow the call.
- A row policy grants no procedure, and a rule on a procedure grants no table.
- A granted call is listed in `PipelineContext.used_objects` with the kind `procedure` and the name `connection/schema.name`.
  Query dispatches only when it finds that record.
  Grants and denials are logged with the user and the procedure, without the arguments.

What a rule does not reach:

- **What the procedure does.** It runs with the worker's database login, and no row policy or column rule applies to what
  it reads or changes.
- **Who the caller is.** User and roles are what the calling service put into the `PipelineContext`.
- **A caller that goes round query.** Whoever reaches dispatch or a worker on its gRPC port passes no policy. Keep those
  ports closed to everything but their one caller.
- **A running service.** Rules are read at the start, and a mounted set replaces the built-in one whole: a new rule is a
  roll of validate.

## HTTP routes

| Method | Path | Purpose |
|---|---|---|
| GET | `/health` | liveness |
| GET | `/ready` | 200 while metadata answers `GetStatus` (or in fixture mode); 503 with `dependencies_down` otherwise |
| GET | `/status` | gRPC port, metadata version, LLM guard flag, `default_top_n`, `max_top_n`, `max_top_n_by_role`, dependency states |

## Configuration

| Env | Default | Meaning |
|---|---|---|
| `VALIDATE_SERVER_PORT` | `7285` | HTTP port |
| `VALIDATE_SERVER_GRPC_PORT` | `7286` | gRPC port |
| `GRPC_REFLECTION_ENABLED` | `false` | gRPC server reflection |
| `METADATA_HOST` or `METADATA_SERVER` | `metadata` | metadata host |
| `METADATA_GRPC_PORT` or `METADATA_SERVER_GRPC_PORT` | `7261` | metadata gRPC port |
| `METADATA_GRPC_DEADLINE_SECONDS` | `30` | deadline of each read of the model and its version |
| `METADATA_POLL_INTERVAL_SECONDS` | `60` | model-version poll |
| `VALIDATE_POLICIES_FILE` | empty | a mounted HOCON file whose `validate.policies` replaces the built-in set |
| `VALIDATE_ROLE_SOURCE` | `bearer` | `bearer` (roles from the token only) or `whois` (expanded through identity) |
| `VALIDATE_WHOIS_BASE_URL` | `http://whois:7110` | identity service, read only with `whois` |
| `VALIDATE_WHOIS_CACHE_TTL_SECONDS` | `300` | cache of expanded roles |
| `VALIDATE_ADMIN_ROLE` | `query-platform-admin` | the role that may send `apply_security = false` |
| `VALIDATE_LLM_GUARD_ENABLED` | `false` | turn the LLM guard on |
| `VALIDATE_LLM_GUARD_GATEWAY_URL` | empty | llm-gateway base URL (e.g. `http://llm-gateway:7280`); enabled without it, the guard approves with an `llm_guard_skeleton` warning |
| `VALIDATE_LLM_GUARD_MODEL` | `claude-haiku-4-5` | the gateway model to ask |
| `VALIDATE_LLM_GUARD_TIMEOUT_MS` | `10000` | guard call timeout |
| `VALIDATE_LLM_GUARD_API_KEY` | empty | sent as `Authorization: Bearer` to the gateway |
| `VALIDATE_LLM_GUARD_FAILURE_POSTURE` | `FAIL_CLOSED` | gateway down or bad verdict: `FAIL_CLOSED` rejects, `FAIL_OPEN` approves with `llm_guard_unavailable` |
| `VALIDATE_DEP_POLL_INTERVAL_SECONDS` | `30` | readiness probe of metadata |
| `VALIDATE_DEP_BACKOFF_BASE_MS`, `VALIDATE_DEP_BACKOFF_MAX_MS` | `1000`, `60000` | its backoff while metadata is down |
| `VALIDATE_ENFORCE_TOP_N` | `true` | apply the row cap |
| `VALIDATE_USE_FIXTURE_MODEL` | `false` | boot without a metadata client (tests, local smoke) |
| `OTEL_ENABLED_VALIDATE` | `false` | OpenTelemetry export |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | `http://localhost:4317` | OTLP endpoint |
| `VALIDATE_OTEL_PROTOCOL` | `grpc` | OTLP protocol |

### Row caps

| Env | Default | Meaning |
|---|---|---|
| `VALIDATE_DEFAULT_TOP_N` | `30` | rows an answer gets when the caller states no limit |
| `VALIDATE_MAX_TOP_N` | = the default | the most a caller may ask for |
| `VALIDATE_MAX_TOP_N_BY_ROLE` | empty | `role:rows,…`: a higher ceiling for callers holding the role (for example `bi-reader:10000`). A role only raises the ceiling; the default stays everyone's. The role name may contain `:` (the rows follow the last one). A malformed entry fails the start. |

Set them through validate's `extraEnv`. A capped answer carries `top_n_applied` (a warning, and a typed notice with
`requested` and `applied`) on its last batch; `/status` shows all three settings.

**Through the Flight SQL edge** a statement asks for as many rows as its caller's ceiling allows: `VALIDATE_MAX_TOP_N`,
or its role's higher value, and its own `LIMIT` lowers that. The default applies to door callers that state no row
window (MCP clients, agents), not to edge statements. A caller with no ceiling role gets `VALIDATE_MAX_TOP_N`, which is
the default unless raised. An answer the ceiling cut carries `top_n_applied` with `requested: 0` and `applied` = the
ceiling. BI clients that read an answer whole (`ttr-sqlalchemy`, so Superset) hold up to the ceiling in memory: size
the role's value for that.

## Build and test

```bash
just build validate
just test-kt validate                         # includes PolicyLatencySpec (in-process evaluation well under 2 ms)
./gradlew :services:validate:componentTest    # component tier (also in just test-component)
just lint validate
```

General commands: [build and test](../../how-to/build-and-test.md). Tag lane `validate/v*`
([release](../../how-to/release.md)).
