# Tatrman Server

Tatrman Server is the open runtime of the Tatrman ecosystem: the deployable product an organization installs to make
its modeled data available to AI agents. It serves the semantic model, runs a deterministic, governed query path from
an entity-level question to typed rows (row-level security injected into the plan, provenance on every answer), and
fronts both with an MCP surface. Apache-2.0.

**Use the LLM for what it is good at, understanding intent, and make everything between intent and data
deterministic.** There is no flag that bypasses the validator: governance is a property of the architecture.

## Documentation

The documentation site is built from [`docs/`](docs/index.md) (`mkdocs.yml` at the root):

- [What it is, who it is for, open and commercial](docs/index.md)
- [Architecture](docs/overview/architecture.md): the units and how they fit
- [Build and test](docs/how-to/build-and-test.md) · [Run locally](docs/how-to/run-locally.md) ·
  [Install with Helm](docs/how-to/install-with-helm.md) · [Release](docs/how-to/release.md)
- [Units](docs/catalog/units.md) (generated) · [APIs](docs/reference/apis.md) ·
  [Configuration](docs/reference/configuration.md)

Published artifacts: `org.tatrman:*` libraries (GitHub Packages; Maven Central for `-RELEASE` cuts) and
`ghcr.io/collite/*` images. The TTR language, translator and editor tooling live in
[ttr-core](https://github.com/Collite/ttr-core).

## License, governance and contributing

Tatrman Server is open source under the **[Apache License 2.0](LICENSE)** (see also [NOTICE](NOTICE)). "Tatrman" and
"Tatrman Server" are trademarks of Collite; see the
**[Trademark Policy](https://github.com/Collite/ttr-core/blob/master/TRADEMARKS.md)**.

- **[CONTRIBUTING.md](CONTRIBUTING.md)**: how to contribute (DCO sign-off, edges and core).
- **[GOVERNANCE.md](GOVERNANCE.md)**: governance (defined in the ttr-core repository).
- **[SECURITY.md](SECURITY.md)**: report a vulnerability privately.
- **[CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md)**: Contributor Covenant 2.1.
