# platform-question

A published task contract and Camunda 7 element template for asking a Tatrman platform a read-only question from an
external workflow engine. It is an interface, not a service: it defines the HTTP call, the configuration schema, the
answer envelope and the engine binding. **No service in this repository implements it.** The `automation` service's
`POST /automation/query` has the same path but a different request shape (see
[automation](automation.md#http-routes)); installing the template alone supplies no HTTP service.

The normative text is
[`contract.md`](https://github.com/Collite/ttr-server/blob/master/connectors/platform-question/contract.md):
endpoints, configuration, variables, limits, the answer envelope, identity and the Camunda binding.

## Interfaces

| | |
|---|---|
| Contract | `POST /automation/query` (body `{config, params}`; `config` is an object or a YAML string), `POST /automation/check` (the same checks without executing), `GET /health`. Every answer is JSON with `status` `ok`, `refused`, `clarify` or `error`. |
| Configuration schema | `config.schema.json` (JSON Schema of the parsed configuration object) |
| Engine binding | Camunda 7 element templates: `camunda7/tatrman-question.json` (English), `camunda7/tatrman-dotaz.json` (Czech); targets Camunda 7.14 and 7.20, needs Connect, Spin and Groovy, no custom Java |
| Sample | `samples/question.bpmn`: start → query → end, looking up an `item` by `item_id` and deriving `item_count` |
| Release artifact | GitHub release `platform-question/v<x.y.z>`: the whole folder as one archive (`platform-question-<x.y.z>.tar.gz`) |
| Image, Helm value key | none |

## Contents

| Path | What |
|---|---|
| `contract.md` | The contract. |
| `config.schema.json` | Configuration schema; validate YAML after parsing it. |
| `examples/valid/`, `examples/invalid/` | Four valid and seven invalid configurations (lane exclusivity, row-prefix safety, nonempty distinct columns). |
| `camunda7/` | The two template localisations. |
| `samples/question.bpmn` | The generic sample process. |
| `test_contract.py` | Offline checks: templates against the vendored Camunda schema, examples against the configuration schema. |
| `vendor/` | The official Camunda element-template schema (MIT, its own licence). |
| `LICENSE`, `NOTICE` | Apache-2.0 for the package. |

## Configuration

The package has no runtime configuration of its own. The template reads two engine JVM system properties at execution
time:

| Property | Meaning |
|---|---|
| `tatrman.url` | The full `/automation/query` endpoint of the implementing service. No default host. |
| `tatrman.token` | The service credential. |

Neither belongs in BPMN or a process variable. An unset or blank property raises an engine incident naming it before
any HTTP call. Set Tomcat's `VersionLoggerListener` to `logArgs="false"` so the token stays out of the startup log, set
`jobExecutorDeploymentAware="false"` in `bpm-platform.xml` for a single-engine deployment, and run the engine in the
data source's time zone.

To use the template, copy either file to the diagram's `.camunda/element-templates/` directory, reload Desktop
Modeler and select it on a service task. The sample process already carries the English template's bindings; change
its model names to those your platform serves and supply `item_id` when starting it. In the template, **Configuration** takes literal YAML or JSON (`{name}` placeholders, never `${…}`),
**Parameters** the process variable names to bind, and **Result** the answer variable (default `tatrman_vysledek`).
The end listener stores the answer as Spin JSON, sets `tatrman_status` and `tatrman_chyba`, and exports each derived
variable; names that are invalid or start with `tatrman_` are skipped with a warning. Process parameters that are absent
or null are omitted, empty strings kept, dates sent in the engine's zone as `yyyy-MM-dd'T'HH:mm:ss`. Lists and objects
become Spin JSON; a decimal becomes a native Double only when its text round-trips unchanged, otherwise an exact
`BigDecimal` (Java serialization, no custom class). The connector uses 5-second
connection and 130-second read timeouts; transport failures become a retryable job incident.

## Build and test

From the repository root:

```bash
python3 -m venv build/platform-question-venv
build/platform-question-venv/bin/pip install jsonschema==4.25.1
build/platform-question-venv/bin/python -m unittest discover -s connectors/platform-question -v
```

The same checks run from the extracted release archive (`python -m unittest discover -s . -v` inside
`platform-question/`). Schema validation does not resolve model names, SQL safety or runtime cardinality; an
implementation must check those.

The `platform-question.yml` workflow validates the package on pull requests. A tag `platform-question/v<x.y.z>` builds
the archive with `git archive`, reruns the tests from the unpacked archive and publishes the GitHub release with the
package's changelog entry: [release](../../how-to/release.md).
