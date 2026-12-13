# morph-studio frontend

Vite + Vue 3 + TypeScript: one stylesheet, three views, a generated client, no design system, no state library, no
auth beyond the deployment's own. The service is documented on the
[morph-studio unit page](../../../docs/reference/units/morph-studio.md).

Built to `dist/`, which the **backend** serves (`api._mount_frontend`): one deployable, one origin, no CORS policy.

```bash
just fe-install      # npm install, once
just fe-dev          # vite on :7291, proxying /v1 to a studio on :7290
just fe-build        # type-check + bundle into dist/
just fe-test         # vitest + @vue/test-utils, jsdom
just fe-api          # regenerate openapi.json and src/api/schema.d.ts
```

`VITE_API_TARGET` and `VITE_PORT` override the proxy target and the dev port.

## The client is generated

`src/api/schema.d.ts` is generated from `openapi.json` and is never edited. That document is dumped from the app's
schema by `../scripts/dump_openapi.py`, and `tests/test_openapi.py` in the backend suite fails if the committed copy
is stale, so a backend change that renames a field breaks the Python suite.

`src/api/client.ts` is the hand-written half: paths and parameters come from the generated `paths` type, so a renamed
endpoint is a compile error, and every failure becomes an `ApiError` carrying the service's message.

## What the components do not decide

* **Which patterns exist**: `GET /v1/vzory`. The inventory is data; a hard-coded option list would miss a new pattern.
* **Which statuses exist, and which transitions are legal**: `GET /v1/machine`. The chips and verdict buttons are the
  machine, so an invented state cannot be shown and a button for a refused edge cannot be built.

## Layout

```
src/
├── api/          schema.d.ts (GENERATED) + client.ts
├── components/   StatusChip · ProvenanceBadge · ParadigmTable · VzorPicker · ProposalDiff
├── composables/  useMachine · useVzory — fetched once, shared
├── router/       /queue · /word/:form · /entry/new · /entry/:id
├── views/        WordView · EntryView + NewEntryView · QueueView
├── feats.ts      UD feature strings → the Czech textbook grid (1.–7. pád)
└── provenance.ts the two provenances, which are not the same thing
```

`feats.ts` orders cases the textbook way rather than UD's alphabetical order, because the sub-pattern inventory maps
onto the tables people learned at school.
