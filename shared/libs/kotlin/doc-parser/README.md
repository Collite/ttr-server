# Document parser

`DocumentParser.parse` returns a tree of document nodes for Markdown, HTML,
PDF and plain text. The separate `parseJsonSections` function returns one
section per object from a JSON object or array of objects, with raw
code-point offsets.

The module also splits paragraphs for downstream ingestion. It does not open
network connections or require a running Pipeline.

## jsoup 1.17.2

The HTML parser uses jsoup 1.17.2, and the library passes jsoup on to your
build. Scanners report CVE-2026-75140 for this version: jsoup's XML reader can
use up the memory on deeply nested namespaces. The advisory names every version
before 1.23.2; in our measurement 1.20.1 to 1.23.1 ran out of memory, and 1.17.2
did not. This library reads HTML only and never reaches the XML reader;
`JsoupXmlReaderSpec` fails if that changes.

If your own code reads XML from others with jsoup, set jsoup to 1.23.2 or later
in your build. That means `Parser.xmlParser()` and `Parser.parseXmlFragment()`,
and also `Jsoup.connect()` and `Jsoup.parse(URL, int)`, which choose the XML
reader by themselves when the server answers with XML.

With 1.18.2 or later this library reads some pages differently. In a page
without a doctype, a table that follows an unclosed `<p>` is no longer a table
node: its text stays in the paragraph, or is lost if a `<b>` is also left open.

## Tests

Run `./gradlew :shared:libs:kotlin:doc-parser:check` from the repository root.
The fixtures are synthetic and the PDF test generates its own input.
