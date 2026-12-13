# metadata

The model service: it loads a TTR model from git repositories (or a mounted directory or an HTTP tar tree), checks it
strictly and serves it over gRPC (`org.tatrman.meta.v1.MetadataService`) and HTTP to every other service of the
governed query path.

Documentation: [metadata](../../docs/reference/units/metadata.md)
