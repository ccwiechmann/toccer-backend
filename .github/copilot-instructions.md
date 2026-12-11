# Repository instructions

## Project and build

This is a Java 25 / Maven 3 command-line application. It reads declarative XML publication configurations, extracts entries through Saxon XPath 3.1, and writes an OpenDocument Text (`.odt`) archive.

- `mvn test` runs JUnit 6/Jupiter tests and the ArchUnit rules. Tests must not use live network access; they install `PageFetcher` fakes through `XPathResolver.setFetcher(...)`.
- `mvn test -Dtest=XPathResolverTest` runs one test class.
- `mvn test -Dtest=XPathResolverTest#resolveXPathEscapesAndNormalizesSpace` runs one test method.
- `mvn test -Dtest=ArchitectureTest` runs the architecture rules only.
- `mvn checkstyle:check` runs Checkstyle only. Sun checks are configured at warning severity and `failsOnError` is enabled.
- `mvn package` compiles, runs tests, and creates `target/toccer-backend-0.0.1.jar` as an executable fat JAR. It intentionally does not run Checkstyle.
- `mvn verify` is the CI-equivalent check: package plus Checkstyle.
- `java -jar target/toccer-backend-0.0.1.jar --input src/main/resources/config/elektor.xml --output output.odt` runs the CLI.
- `mvn exec:exec` explicitly regenerates JAXB classes from `src/main/resources/inputSchema.xsd` into `src/main/generated`.

GitHub Actions runs `mvn -B verify --file pom.xml` on Java 25.

## Architecture

The entry point is `io.ccw.toccer.backend.ToccerMain`. It parses Picocli options into `ToccerSettings` and invokes this fluent pipeline:

1. `Toc.create(settings).loadFinalSites()` loads and JAXB-validates the XML, expands the configured page strategy, follows nested `next` XPath nodes, and produces final page requests.
2. `generateTocEntries()` fetches each final page and resolves title, author, page, volume, and category XPath expressions into `TocEntry` values.
3. `exportToOdt()` groups and sorts entries, then replaces XML fragments in the ZIP-based ODT template and writes the output archive.

Keep the dependency direction in one cycle-free direction:

- `model` is the lowest hand-written layer and should remain independent of feature packages.
- `xpath` owns HTTP/fetching and Saxon/XPath parsing/evaluation.
- `configuration` owns JAXB/schema loading and expansion of configured page strategies.
- `odt` owns rendering and ODT archive mutation only.
- `toc` orchestrates `configuration`, `xpath`, `model`, and `odt`; it must not be pulled into feature packages.
- `ToccerMain` is the CLI front door.
- `generated` JAXB classes are a leaf and must not depend on hand-written backend packages.

Enforced top-level cycles and these layering rules are in `src/test/java/io/ccw/toccer/backend/qa/ArchitectureTest.java`.

## XML configuration and generated sources

The XSD `src/main/resources/inputSchema.xsd` is authoritative for publication XML. Ready-made examples are under `src/main/resources/config/`.

- JAXB types are checked in under `src/main/generated` and are excluded from the normal source layout, then added by `build-helper-maven-plugin`.
- Change `src/main/generated` only by changing `inputSchema.xsd` and running `mvn exec:exec`. Normal Maven lifecycle phases do not regenerate it.
- The schema supports `numberStrategy`, `countStrategy`, `fixedPostUrlStrategy`, and `multiDataOnOnePageCountStrategy`, plus nested `next` XPath nodes and optional cached XPath results.
- `{0}` is a per-strategy/per-record placeholder. Cached values are referenced by `{name}`.
- XPath expressions for HTML use the namespace prefix `html` bound to `http://www.w3.org/1999/xhtml`. TagSoup/Saxon is configured to parse tolerant HTML.

When changing configuration fields, keep the XSD, JAXB generation, `XmlConfigurationReader`, `ToccerSettings`, and relevant tests synchronized.

## Page fetching and XPath behavior

- `XPathResolver.fetcher` is volatile and defaults to `HttpPageFetcher`; use `XPathResolver.setFetcher(...)` in tests and reset it to `null` in teardown.
- `XPathResolver.getProcessor()` is one shared thread-safe Saxon `Processor` configured with TagSoup.
- `Source` is immutable and caches a parsed Saxon node by processor. Reusing it avoids reparsing the same fetched document.
- JSON strategies are converted to HTML before XPath evaluation.
- POST requests carry configured headers and content, and fixed POST URLs are handled by `FixedPostUrlStrategy`.
- Resolved field lists are zipping arrays: title, author, optional page/volume, and category counts must agree or `Toc.generateTocEntries()` raises `ToccerException`.
- XPath values are normalized and HTML/XML-escaped in a deliberate historical pipeline. Preserve raw values in `TocEntry` setters and use `*ForXml` accessors for rendering.

## ODT rendering

ODT output is built from `src/main/resources/odt/`:

- `odtTemplate.zip` is the base OpenDocument package.
- `*.xml.template` fragments contain `{...}` placeholders and are cached in `OdtExporter`.
- `OdtExporter` opens the template ZIP through the JDK ZIP filesystem and replaces `content.xml` and `styles.xml`.
- `TocEntry` and `OdtExporter` are responsible for separate sorting concerns: `TocEntry.compareTo` orders entries, while `OdtExporter` optionally sorts categories alphabetically or derives category order from volumes.

## CLI and error conventions

Picocli options are `-i`/`--input` and `-o`/`--output`; both are required. `ToccerMain` distinguishes command-line misuse (exit 1) from pipeline failures (exit 2).

For predictable failures, throw `ToccerException` with a descriptive context (missing template, fetch failure, invalid/missing XPath result, inconsistent field sizes). Do not convert expected pipeline failures into unexpected exception stack traces.
