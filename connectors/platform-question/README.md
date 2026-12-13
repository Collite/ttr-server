# Platform question

A free, Apache-2.0 task contract and Camunda 7 element template for asking a Tatrman platform a read-only question from
an external workflow engine. This folder is an interface (contract, configuration schema, examples, two template
localisations and a sample BPMN process), not a service: installing the template alone supplies no HTTP service.

- [`contract.md`](contract.md): the contract.
- Documentation (use with Camunda 7, validation, release):
  [platform-question](https://github.com/Collite/ttr-server/blob/master/docs/reference/units/platform-question.md)

See [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE); the vendored Camunda schema keeps its own MIT licence
([`vendor/README.md`](vendor/README.md)).
