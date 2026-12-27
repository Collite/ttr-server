# Compiled bundles

What `ttrp build` makes, laid out as a commit of a model repository has it. **Generated: never edit `model/` or
`automation/`.** The sources are the sample workflows of `Collite/ttr-core` at the tag of this repository's grammar pin
(`release_order`, `release_blocked_order`, `format_release`, and every recipe with its rule sets) and the texts in `texts/`,
for what the sample lacks: workflows, with the schemas of their requests and results in `value_schemas.ttrm` and
`decide_schemas.ttrm`, recipes in `texts/recipes` and rule sets in `texts/rules`.

```sh
bash scripts/rebuild-automation-fixtures.sh <ttrp-cli> <checkout of Collite/ttr-core>
```

The bundles a service must refuse are written by hand, in `../workflow-bundles`.
