# Tatrman Server

Tatrman Server is the open runtime of the Tatrman ecosystem: the deployable product that makes an organization's
modeled data available to AI agents. It serves the semantic model (`metadata`), runs a deterministic, governed query
path from an entity-level question to typed rows, and fronts both with an MCP surface. Apache-2.0.

## The thesis

Use the LLM for what it is good at, understanding intent, and make everything between intent and data deterministic.
An agent binds a user's words to modeled entities and asks its question over those entities, never over physical
tables. The server does the rest: it translates the entity-level query to a physical plan, injects row-level security
into the plan, routes the plan to an engine and streams typed results back with provenance. There is no flag that
bypasses the validator: governance is a property of the architecture.

"Preparing data for AI consumption" here means a machine-readable semantic model with a governed execution path under
it, so any agent from any vendor can be given safe access through a contract instead of through trust.

## Who it is for

Teams that hold valuable data in a warehouse and want AI agents to ask questions of it without handing the model a
database connection: data platform engineers, analytics engineers, and the security owners who sign off on "an LLM
can now query production".

## Open and commercial

The Tatrman Platform is the Tatrman Server, Kantheon and the Tatrman Studio. The language, the contracts and an engine
that answers through the LLM are open source under Apache-2.0 (`ttr-core` and this repository). The commercial modules
of the Server, the Kantheon personas and the Studio are closed source.

| Here, open | Not here | Where it is |
|---|---|---|
| metadata, the governed query path, the workers, the LLM gateway, automation, the MCP tools | — | — |
| the resolver; basic time (`chrono`), geo and money | phrase scanning and the advanced time readings | the time service, a commercial module; it speaks the same `grounding.v1`, where `Scan` is an optional capability |
| `nlp`: parsing, lemmatization, morphology, NER, gazetteer lists, source loading, the stage protocol | the NLP rule engine, its DSL and rule-pack compilation | the `nlp-rules` image, a commercial module |
| `golem-py`, the showcase agent, with its LLM lane | the personas | Kantheon |
| the connectors: the n8n nodes, the platform-question contract and Camunda template, OpenMetadata | the Studio | the Tatrman Studio |

A miss in the open engine goes to the LLM; the commercial modules save that call or find what the open engine misses.

## Where to start

- [Architecture](overview/architecture.md): the units and how they fit.
- [Build and test](how-to/build-and-test.md), then [run locally](how-to/run-locally.md).
- [Units](catalog/units.md): every unit with its APIs and dependencies (generated).
- [APIs](reference/apis.md): the gRPC services, HTTP surfaces, MCP tools and the Flight SQL edge.
