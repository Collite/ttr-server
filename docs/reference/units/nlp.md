# nlp

The NLP front: tokenization, lemmas, part of speech, dependency parse, named entities and language detection, routed
per operation and language to separate engine backends. It also runs named pipelines (engine ops, then gazetteer
lists, then installed stages) and the in-process Czech morphology. The front itself is engine-free: every
model-bearing engine is an HTTP backend in its own image, and only language detection runs in-process. It sits in the
[understanding layer](../../overview/understanding.md#nlp).

## Interfaces

| Interface | Port | What |
|---|---|---|
| gRPC | 7271 | `org.tatrman.nlp.v1.NlpService`, the service contract: `Analyze`, `BatchLemmatize`, `GetStatus`, `RunPipeline`, `ReloadPacks`, `ReportToken` ([gRPC services](../apis.md#grpc-services)) |
| HTTP | 7270 | a dev and health mirror of `Analyze`; no pipeline surface |

Images and Helm values (umbrella chart key `nlp`):

| Image (`ghcr.io/collite/…`) | Source | Port | Helm toggle | Default |
|---|---|---|---|---|
| `nlp` | `services/nlp` | 7270, 7271 | `nlp.enabled` | on |
| `nlp-stanza` | `services/nlp/backends/stanza` | 8090 | `nlp.backends.stanza.enabled` | on |
| `nlp-spacy` | `services/nlp/backends/spacy` | 8091 | `nlp.backends.spacy.enabled` | on |
| `nlp-morphodita` | `services/nlp/backends/morphodita` | 8080 | `nlp.backends.morphodita.enabled` | off (UFAL model, CC BY-NC-SA) |
| `nlp-nametag3` | `services/nlp/backends/nametag3` | 8001 | `nlp.backends.nametag3.enabled` | off (UFAL model, CC BY-NC-SA) |

Consumers: [lex-matcher](lex-matcher.md) (`BatchLemmatize`, `Analyze` for entity profiles), the
[resolver](resolver.md) (`Analyze`, `GetStatus`), [nlp-mcp](nlp-mcp.md) (`Analyze`), [morph-studio](morph-studio.md)
(`ReloadPacks`). The `ttrnlp.client.NlpClient` in [ttr-nlp](ttr-nlp.md) wraps the gRPC contract.

## Operations and engines

| Operation | Engines |
|---|---|
| `TOKENIZE` | Stanza, spaCy, MorphoDiTa |
| `SENTENCE_SPLIT` | Stanza, MorphoDiTa |
| `LEMMATIZE`, `POS_TAG` | Stanza, MorphoDiTa |
| `DEP_PARSE` | Stanza |
| `NER` | Stanza, spaCy, NameTag 3 |
| `DETECT_LANGUAGE` | langid (lingua), in-process |

Every backend is launched with an explicit model id, and every response echoes `used[]` (engine, model, version).
`GetStatus` returns the capability matrix with each routed (language, op)'s pinning tier: `SELF_HOSTED_PINNED`
(in-cluster) or `REMOTE_UNPINNED` (a remote endpoint or the LLM-emulated engine).

### Lanes and routing

`lane` decides which engines are registered, not only which is preferred.

| Lane | Engines | Czech routing |
|---|---|---|
| `default` | Stanza, spaCy, langid | Stanza for tokenize, sentence split, lemma, POS and parse. `NER.cs` is unrouted: no capability row, the response carries `NLS-NLP-011`, every other op still runs. |
| `option` | adds MorphoDiTa and NameTag 3 | MorphoDiTa for tokenize, sentence split, lemma and POS; Stanza for the parse; NameTag 3 for NER |

English routes to Stanza, with spaCy as the NER fallback. Routing keys use a bare primary subtag (`LEMMATIZE.cs`). A
request's `language` is folded to that subtag before lookup, so `en-US`, `en_US` and `EN` route as `en`. A region in
a routing key (`LEMMATIZE.en-US`) is refused at boot.

A remote backend's rate limit is never queued: a call over the limit skips the op with `RG-NLP-004` and the rest of
the analysis runs. `Analyze` and `BatchLemmatize` run on a worker thread, so a slow backend delays only its own
request.

When an engine fails, `Analyze` answers without it and says so in `messages`. `BatchLemmatize` has no such field: the
call fails with `UNAVAILABLE` and the engine's name and reason, whichever engine serves the lemmas, and one warning is
logged. An empty lemma list always means a text without words, or a language only the floor serves (`used` says
`floor`).

With `include_features`, `BatchLemmatize` also gives the negation and the degree of each lemma (`LemmaList.features`), for `doručený` is the
lemma of `nedoručených` too. Only MorphoDiTa fills them; from any other engine the list is empty.

The Stanza backend uses only the models in its image and downloads nothing.

### LLM-emulated engine

`engines.llm_emulated` lets a language model stand in for an engine, through the LLM gateway, for an estate that
cannot host the UFAL stack. It is off, and nothing routes to it in the shipped file. Enabling it and routing an op to
it are separate decisions; a config that routes to it while it is disabled refuses to load. It covers `LEMMATIZE`,
`POS_TAG` and `NER` in `cs` and `en`, and every route it serves carries the `REMOTE_UNPINNED` tier. When the model's
answer cannot be used, the reason says which token or entity, how long and where; it never quotes the text.

### Pipelines, lists and stages

A pipeline (`pipelines:` in `config.yaml`, or `NLP_PIPELINES`) is `{ops, gazetteer, stages, morph}`: engine ops, then
gazetteer lists, then installed stages in order. A stage is any installed distribution registered in the
`ttrnlp.stages` entry-point group ([ttr-nlp](ttr-nlp.md#pipeline-stages)). The rule stage `rules` is a commercial
module and is not in this image; a pipeline naming a stage that is not installed fails validation with
`NLS-PACK-006`.

Sources load fail-all: one bad file and nothing loads. The service still serves `Analyze`, reports `ready=false`,
puts the diagnostics on `GetStatus.pack_state`, and refuses `RunPipeline` with `FAILED_PRECONDITION`. `ReloadPacks`
validates into a new snapshot and swaps atomically; a refusal (`applied=false`, `NLS-PACK-010`) leaves the previous
snapshot serving. List and stage content belongs to each world: mount it at `packs.sources` / `lists.sources` (chart
values `packs.configMapName` / `lists.configMapName`).

A stage may report itself unavailable. Its files are skipped with one `NLS-PACK-007` error, independent sources still
load, and `RunPipeline` refuses only the pipelines that need it. When a stage reports entitlement, the service also
serves `/health` with `licensed` and `reason`.

### Czech morphology

A pipeline with `morph: true` runs the curated Czech lexicon in-process: `MORPH_TOKENIZE` + `MORPH_ANNOTATE`
replace `TOKENIZE` + `LEMMATIZE`. `SENTENCE_SPLIT`, `NER` and `DEP_PARSE` still run on engines and merge onto the same
document; their tokens do not. A request in a language the snapshot does not declare takes the engine path.
`GetStatus` gains a `LEMMATIZE.cs` row with `engine: lexicon` and `morph_state` (version, rows, forms, worlds,
content hash). `ReloadPacks` re-reads packs and the snapshot together.

`morph.sources` lists the `morph/v*` snapshot, its member files, then world overlays. A `morph: true` pipeline with no
sources refuses to boot; a declared source that does not load reports `LM-MORPH-001` and costs only the morph
pipelines until the next `ReloadPacks`. Misses go to `morph.queue.sink` (`url:<morph-studio>`, `dir:<path>` or
`none`) with `spool_dir` as the fallback. `ReportToken` feeds the same queue, deduplicated on `(world, token)`; a world
this front does not serve gets `accepted=false` with `LM-MORPH-007`. `spans: false` (the default) drops the
surrounding text at the sink.

## HTTP routes

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/healthz` | liveness |
| `GET` | `/health` | the same body plus `licensed` and `reason`; served only when a stage reports entitlement |
| `GET` | `/readyz` | readiness: 503 when no engine is available |
| `GET` | `/version` | service version and engines |
| `POST` | `/v1/analyze` | `{text, language, ops, mode, engineHints}`; `mode` is `NORMAL` or `COMPARE` (every engine that supports the op) |

## Configuration

The service reads `config.yaml` (path override `CONFIG_FILE`) and these environment variables:

| Variable | Default | Meaning |
|---|---|---|
| `NLP_SERVICE_HOST` | `0.0.0.0` | bind host |
| `NLP_SERVICE_PORT` | `7270` | HTTP mirror port |
| `NLP_SERVICE_GRPC_PORT` | `7271` | gRPC port |
| `CONFIG_FILE` | `config.yaml` | the config file |
| `NLP_LANE` | `default` | `default` or `option`; an unknown value is logged and ignored |
| `NLP_UFAL_ENDPOINT_MODE` | `self_hosted` | `lindat` points MorphoDiTa and NameTag 3 at the public LINDAT endpoints (`REMOTE_UNPINNED`) |
| `NLP_MORPHODITA_URL`, `NLP_NAMETAG3_URL` | from `config.yaml` | override one backend endpoint |
| `NLP_LLM_EMULATED_ENABLED`, `_URL`, `_MODEL`, `_API_KEY` | `false`, `http://llm-gateway:8080`, `claude-haiku-4-5`, empty | the LLM-emulated engine; the key comes from a Secret |
| `NLP_PIPELINES` | none | JSON object of pipeline name → `{ops, gazetteer, stages, morph}`, merged over `pipelines:` by name; a value that does not parse is logged and dropped |
| `NLP_MORPH_SOURCES` | none | comma-separated morph sources |
| `NLP_MORPH_WORLD` | none | the world whose misses these are; must be a declared world |
| `NLP_MORPH_QUEUE_SINK` | `none` | `url:<base>`, `dir:<path>` or `none` |
| `NLP_MORPH_QUEUE_SPOOL_DIR` | none | the spool used when the sink is unreachable |
| `LOG_LEVEL` | `INFO` | log level |

`config.yaml` keys:

| Key | Default | Meaning |
|---|---|---|
| `engines.<name>.{enabled,url,model,model_version,tier,timeout_seconds,max_retries}` | see the file | one backend; `rate_limit_per_minute` for a remote tier |
| `lane`, `op_routing`, `lane_overrides` | `default`, the default-lane table, `option` overlay | routing (`{OP}.{lang}` → engine, plus `.fallback`) |
| `packs.sources`, `lists.sources` | `/etc/nlp/packs`, `/etc/nlp/lists` | stage and list source directories or `http(s)` URLs |
| `morph.{sources,world,queue,worlds}` | empty | Czech morphology; `worlds.<id>.{spans,retention_days}` |
| `pipelines` | `{}` | named pipelines |
| `default_language`, `log_level` | `cs`, `INFO` | |

### Diagnostics

| Code | Severity | Meaning |
|---|---|---|
| `RG-NLP-001` | error | no backend reachable for a routed (language, op) at startup |
| `RG-NLP-002` | warning | the route uses a `REMOTE_UNPINNED` tier |
| `RG-NLP-003` | error | a backend answered without an explicit model id |
| `RG-NLP-004` | warning | a remote rate limit is spent; the op was skipped |
| `RG-NLP-010` | info | unsupported (language, op): the degrade floor (tokenize, fold, langid) applied |
| `NLS-NLP-011` | warning | the active lane routes no engine for this op; the op was skipped |
| `NLS-PACK-001` … `007` | error | source schema, cross-check, list, pipeline reference, stage not installed (`006`), stage unavailable (`007`) |
| `NLS-PACK-010` | error | `ReloadPacks` refused; the previous snapshot serves |
| `LM-MORPH-001` | error | a morph source did not load |
| `LM-MORPH-007` | info | `ReportToken` for a world this front does not serve, or no sink wired |

## Build and test

```bash
just test-py services/nlp        # pytest (regenerates the proto stubs first)
just lint-py nlp                 # ruff
cd services/nlp && uv run python src/main.py   # gRPC 7271 + HTTP 7270
```

The proto stubs are generated into `services/nlp/generated/` (gitignored) by `scripts/gen_proto.py`.

`services/nlp/docker-compose.offline.yml` brings up the front with the MorphoDiTa and NameTag 3 backends and no
external egress; its header holds the build commands, a `grpcurl` example and the component-test command
(`just test-py services/nlp -m component`).

Build a backend image with `just nlp-backend-image <name> <version> [push]` (`linux/amd64`). MorphoDiTa and NameTag 3
bake a LINDAT model and need `MODEL_URL` (and `MODEL_SHA256` to pin the digest); for MorphoDiTa the recipe checks that
the Dockerfile's `MODEL_ID`, `engines.morphodita.model` and the image's `GET /models` agree before it pushes.

Tag lanes: `nlp/v<x.y.z>`, `nlp-stanza/v<x.y.z>` and `nlp-spacy/v<x.y.z>` build images through `release-image.yml`;
the MorphoDiTa and NameTag 3 images are built with the recipe or the manual `release-nlp-backends.yml`. See
[build and test](../../how-to/build-and-test.md), [release](../../how-to/release.md) and
[evals](../../how-to/run-the-evals.md#nlp-emulation-quality).
