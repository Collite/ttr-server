# Compiled bundles

What `ttrp build` 0.23.0 made, laid out as a commit of a model repository has it. **Never edit `model/` or
`automation/`, and do not build them anew:** they show that bundles of that compiler are read as before. Bundles of the
current compiler are in `../compiled-bundles-current`. The sources are the sample workflows of `Collite/ttr-core` at 0.23.0
(`release_order`, `release_blocked_order`, `format_release`) and the texts in `texts/`, with the schemas of their requests
and results in `value_schemas.ttrm`, for what the sample lacks.

The bundles a service must refuse are written by hand, in `../workflow-bundles`.
