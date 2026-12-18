# Document parser

`DocumentParser.parse` returns a tree of document nodes for Markdown, HTML,
PDF and plain text. The separate `parseJsonSections` function returns one
section per object from a JSON object or array of objects, with raw
code-point offsets.

The module also splits paragraphs for downstream ingestion. It does not open
network connections or require a running Pipeline.

Run `./gradlew :shared:libs:kotlin:doc-parser:check` from the repository root.
The fixtures are synthetic and the PDF test generates its own input.
