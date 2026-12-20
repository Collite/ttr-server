# Document parser

`DocumentParser.parse` returns a tree of document nodes for Markdown, HTML,
PDF and plain text. The separate `parseJsonSections` function returns one
section per object from a JSON object or array of objects, with raw
code-point offsets.

The module also splits paragraphs for downstream ingestion. It does not open
network connections or require a running Pipeline.

## How HTML is read

The HTML parser uses jsoup 1.24.1, and the library passes jsoup on to your
build. A page is read as a browser reads it, with two differences:

- A page without a doctype is read by the same rules as a page with one. A table
  that follows an unclosed `<p>` is therefore a table node of its own.
- A tag that closes itself, as in XHTML, is closed: `<script src="x"/>` or
  `<a name="x"/>` does not take in what follows it.

A page whose `<title>` is never closed has no text: all of it is the title. The
text in `<iframe>`, `<noframes>` and `<noembed>` is left out, as browsers do, so
a page of frames has no text either.
`HtmlReadingSpec` shows these and other cases with the tree they give.

## Tests

Run `./gradlew :shared:libs:kotlin:doc-parser:check` from the repository root.
The fixtures are synthetic and the PDF test generates its own input.
