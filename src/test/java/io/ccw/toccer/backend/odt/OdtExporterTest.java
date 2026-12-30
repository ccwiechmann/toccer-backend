package io.ccw.toccer.backend.odt;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.ccw.toccer.backend.model.TocEntry;

class OdtExporterTest {

    @TempDir
    Path tempDir;

    private Path export(Map<String, List<TocEntry>> entriesByCategory) throws Exception {
        final Path output = tempDir.resolve("out.odt");
        new OdtExporter(output.toString(), entriesByCategory, false, "Pub", "Contents", "Page").export();
        return output;
    }

    private String readPart(Path odtFile, String part) throws Exception {
        try (ZipFile zip = new ZipFile(odtFile.toFile())) {
            final ZipEntry entry = zip.getEntry(part);
            try (InputStream stream = zip.getInputStream(entry)) {
                return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
    }

    @Test
    void rendersLabelsTitleAuthorAndPage() throws Exception {
        final TocEntry entry = new TocEntry(0);
        entry.setTitle("My Article");
        entry.setAuthor("Alice");
        entry.setPage("12");
        entry.setCategory("Science");

        final Path odt = export(Map.of("SCIENCE", List.of(entry)));
        final String content = readPart(odt, "content.xml");
        final String styles = readPart(odt, "styles.xml");

        assertTrue(styles.contains("Pub"), "publication label should be applied (styles.xml)");
        assertTrue(content.contains("Contents"), "TOC label should be applied");
        assertTrue(content.contains("Page"), "issue-page label should be applied");
        assertTrue(content.contains("SCIENCE"), "category heading should be rendered (upper-cased)");
        assertTrue(content.contains("Alice"), "author should be rendered");
        assertTrue(content.contains("My Article"), "title should be rendered");
        assertTrue(content.contains("12"), "page number should be rendered");
    }

    @Test
    void rendersEntryWithoutPageOrVolume() throws Exception {
        final TocEntry entry = new TocEntry(0);
        entry.setTitle("Bare Title");
        entry.setAuthor("Bob");
        entry.setCategory("Misc");

        final String content = readPart(export(Map.of("MISC", List.of(entry))), "content.xml");
        assertTrue(content.contains("Bare Title"), "title should be rendered");
        assertTrue(content.contains("Bob"), "author should be rendered");
    }

    @Test
    void entriesAreSortedByPageWithinCategory() throws Exception {
        final TocEntry second = new TocEntry(0);
        second.setTitle("Second");
        second.setPage("30");
        final TocEntry first = new TocEntry(1);
        first.setTitle("First");
        first.setPage("5");

        final String content = readPart(export(Map.of("CAT", List.of(second, first))), "content.xml");
        assertTrue(content.indexOf("First") < content.indexOf("Second"), "smaller page number should come first (5 before 30)");
    }

    @Test
    void blankCategoryRendersNoHeading() throws Exception {
        final TocEntry entry = new TocEntry(0);
        entry.setTitle("Front Matter");
        entry.setPage("1");

        final String named = readPart(export(Map.of("MYCAT", List.of(entry))), "content.xml");
        assertTrue(named.contains("text:style-name=\"Contents_20_1\""),
                "sanity: a real category renders its heading paragraph");

        final String blank = readPart(export(Map.of("", List.of(entry))), "content.xml");
        assertTrue(blank.contains("Front Matter"), "entry is still rendered without a category");
        assertFalse(blank.contains("text:style-name=\"Contents_20_1\""),
                "no category heading paragraph is emitted for a blank category");
    }

    @Test
    void valueColumnWidthFollowsLongestValue() throws Exception {
        final TocEntry narrow = new TocEntry(0);
        narrow.setTitle("Narrow");
        narrow.setPage("3");
        narrow.setCategory("CAT");
        final TocEntry wide = new TocEntry(1);
        wide.setTitle("Wide");
        wide.setVolume("10");
        wide.setPage("1234");
        wide.setCategory("CAT");

        final String styles = readPart(export(Map.of("CAT", List.of(narrow, wide))), "styles.xml");
        // est("10, 1234") = 6 digits + comma + space = 1.33 cm
        // -> 16.0 - 1.33 - 0.25 = 14.42 cm -> rounded to "14.4cm"
        assertTrue(styles.contains("style:position=\"14.4cm\""),
                "tab stop must leave room for the widest value in the document");
        assertFalse(styles.contains("14.695cm"), "static template width must not leak into exports");
    }

    @Test
    void longTitleBreaksSoValueStaysWithIt() throws Exception {
        final StringBuilder longTitle = new StringBuilder();
        for (int i = 0; i < 10; i++) {
            longTitle.append("Research Article About Distributed Systems ");
        }
        final TocEntry longEntry = new TocEntry(0);
        longEntry.setTitle(longTitle.toString());
        longEntry.setPage("123");
        longEntry.setCategory("CAT");
        final TocEntry shortEntry = new TocEntry(1);
        shortEntry.setTitle("Short Title");
        shortEntry.setPage("7");
        shortEntry.setCategory("CAT");

        final String content = readPart(export(Map.of("CAT", List.of(longEntry, shortEntry))), "content.xml");
        assertTrue(content.contains("<text:line-break/>"),
                "a title too wide for one line must carry an explicit break");
        final int start = content.lastIndexOf("<text:p text:style-name=\"P8\">",
                content.indexOf("Short Title"));
        final String shortParagraph = content.substring(start, content.indexOf("Short Title"));
        assertFalse(shortParagraph.contains("<text:line-break/>"), "a short title must not be broken");
        assertTrue(content.contains("123"), "the value must still be rendered after the breaks");
    }

    @Test
    void keepTogetherProtectsAuthorEntryAndCategoryBlocks() throws Exception {
        final TocEntry entry = new TocEntry(0);
        entry.setTitle("My Article");
        entry.setAuthor("Alice");
        entry.setPage("12");
        entry.setCategory("Science");

        final Path odt = export(Map.of("SCIENCE", List.of(entry)));
        final String content = readPart(odt, "content.xml");
        final String styles = readPart(odt, "styles.xml");
        assertTrue(content.contains("fo:keep-together=\"always\" fo:keep-with-next=\"always\""),
                "author style must keep itself together and with its entry");
        assertTrue(content.contains("fo:keep-together=\"always\""),
                "entry style must keep its own lines together");
        assertTrue(styles.contains("fo:keep-with-next=\"always\""),
                "category heading must keep with the first entry");
    }
}
