# Released writer approval fixtures

All six evidence cases are output of the published **ttrp 0.22.3** CLI. They cannot be built again: no later compiler
reads the texts of these recipes. The fulfilment approval snapshot keeps the superseded text fingerprint for the
stale-approval regression.

`ApprovalFixture.copyTo` replaces the hero ER, binding and
DB directories with this fixture's `model.ttrm`, `binding.ttrm` and `db.ttrm`.
The slice maps all five order attributes to `dbo.sales_order` without hero-only
references, and maps the customer and return-request entities used by other native
cases. The generated-ids case also adds its proposal ER, binding and DB files.
The real loader must report zero warnings for every variant.

The base and unqualified cases wire the defaulted writer and hold transition.
Generated IDs add two identical bigint writer proposals; obligations add equal
proposals and a conflicting-date companion. Fulfilment wires qualified stdlib
obligation transitions and keeps evidence for both project and injected stdlib
targets. All native sinks survive the grammar cut: writer, transition, obligation.

The component cases cover governed Open/evaluate, retries, close/restart, exact
keys, defaults, and obligation lookup refusals with the real PostgreSQL ledger.
Query tables are canned except where the fulfilment tests execute SQL in DuckDB.
Physical writes, process-engine delivery and live Hartland certification belong
to their own stages.
