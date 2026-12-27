# Compiled bundles of the current compiler

What the `ttrp build` of this repository's grammar pin makes, laid out as a commit of a model repository has it.
**Generated: never edit `model/` or `automation/`.** The sources are the sample workflows of `Collite/ttr-core` at the tag
of the pin and the texts in `texts/`.

```sh
bash scripts/rebuild-automation-fixtures.sh <ttrp-cli> <checkout of Collite/ttr-core>
```

`../compiled-bundles` holds bundles of compiler 0.23.0, which gave a decimal and a float the same type. The service reads
both, and a stored bundle is not compiled again, so those stay as they are.
