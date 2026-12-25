# Connectors

Integration packages for external systems. Each is built and released on its own.

- [`n8n-nodes-tatrman/`](n8n-nodes-tatrman/README.md): an n8n node (Tatrman Trigger, with its credential) that starts
  a workflow when an `automation` run closes. An npm package and a derived n8n image.
- [`openmetadata/`](openmetadata/README.md): `ttr-connect-openmetadata`, which projects a model export into an
  OpenMetadata catalog. A Python CLI and an image.
- [`platform-question/`](platform-question/README.md): the read-only question contract and Camunda 7 templates.
  Released as one archive.

Documentation: [n8n-nodes-tatrman](../docs/reference/units/n8n-nodes-tatrman.md) ·
[openmetadata](../docs/reference/units/openmetadata.md) · [platform-question](../docs/reference/units/platform-question.md)
