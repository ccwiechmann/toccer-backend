package io.ccw.toccer.backend.odt;

import java.io.File;
import java.io.IOException;
import java.io.Writer;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.ccw.toccer.backend.ToccerException;
import io.ccw.toccer.backend.model.TocEntry;

public class OdtExporter {

    private static final Logger LOG = LoggerFactory.getLogger(OdtExporter.class);

    // Templates are small, immutable classpath resources; loading them once
    // per JVM avoids re-reading (and re-decoding) the same bytes for every
    // entry when rendering large tables of contents.
    private static final Map<String, String> TEMPLATE_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, byte[]> BINARY_CACHE = new ConcurrentHashMap<>();

    // Line geometry of the rendered table of contents (A4, Calibri 11 pt):
    // usable text width, the entry indent (margin plus two spaces) and a
    // safety slack so that width estimates err towards breaking too early
    // instead of splitting a value across two lines.
    private static final double LINE_WIDTH_CM = 16.0;
    private static final double ENTRY_INDENT_CM = 0.6;
    private static final double WIDTH_SLACK_CM = 0.5;
    private static final double TAB_STOP_MARGIN_CM = 0.25;
    private static final double TAB_STOP_MAX_CM = 15.8;
    private static final double DIGIT_WIDTH_CM = 0.19;
    private static final double DASH_WIDTH_CM = 0.12;
    private static final double COMMA_WIDTH_CM = 0.10;
    private static final double SPACE_WIDTH_CM = 0.09;
    private static final double LETTER_WIDTH_CM = 0.16;
    private static final int MAX_EXPLICIT_BREAKS = 3;

    private String filepath;
    private Map<String, List<TocEntry>> entriesByCategory;
    private boolean isSortCategories;
    private String labelNameOfPublication;
    private String labelToc;
    private String labelIssuePage;

    /**
     * Creates an exporter with the parameters taken from the pipeline.
     *
     * @param filepath output file (absolute or relative path)
     * @param entriesByCategory TOC entries grouped by category
     * @param isSortCategories whether categories may be alphabetical
     * @param labelNameOfPublication label for the publication name
     * @param labelToc label for the TOC section
     * @param labelIssuePage label for the issue / page column
     */
    public OdtExporter(String filepath, Map<String, List<TocEntry>> entriesByCategory, boolean isSortCategories,
            String labelNameOfPublication, String labelToc, String labelIssuePage) {
        this.filepath = filepath;
        this.entriesByCategory = entriesByCategory;
        this.isSortCategories = isSortCategories;
        this.labelNameOfPublication = labelNameOfPublication;
        this.labelToc = labelToc;
        this.labelIssuePage = labelIssuePage;
    }

    /**
     * Renders the template, groups entries by category and writes the ODT file.
     */
    public void export() {
        final StringBuilder builderContentXml = new StringBuilder(100000);
        builderContentXml.append(getXmlFile("odt/odtPrefix.xml.template")
                .replace("{labelIssuePage}", labelIssuePage).replace("{labelToc}", labelToc));

        final List<String> categories = new ArrayList<>(entriesByCategory.keySet());
        if (isSortCategories) {
            Collections.sort(categories);
        } else {
            Collections.sort(categories, new Comparator<String>() {
                @Override
                public int compare(String o1, String o2) {
                    final TocEntry entry1 = entriesByCategory.get(o1).iterator().next();
                    final TocEntry entry2 = entriesByCategory.get(o2).iterator().next();
                    final String volume1 = entry1.getVolumeForXml();
                    final String volume2 = entry2.getVolumeForXml();
                    // Fall back to the entry id if either category has no volume.
                    if (volume1 == null || volume2 == null) {
                        return entry1.getId().compareTo(entry2.getId());
                    }
                    // Numeric volumes sort numerically, everything else as string.
                    final boolean numeric1 = StringUtils.isNumeric(volume1);
                    final boolean numeric2 = StringUtils.isNumeric(volume2);
                    if (numeric1 && numeric2) {
                        return Integer.valueOf(volume1).compareTo(Integer.valueOf(volume2));
                    }
                    if (numeric1) {
                        return -1;
                    }
                    if (numeric2) {
                        return 1;
                    }
                    return volume1.compareTo(volume2);
                }
            });
        }

        int counter = 0;
        for (final String category : categories) {
            // No category heading when the source provides no real categories.
            if (StringUtils.isNotBlank(category)) {
                builderContentXml.append(
                        getXmlFile("odt/odtCategory.xml.template").replace("{category}", category));
            }

            final List<TocEntry> entries = new ArrayList<>(entriesByCategory.get(category));
            Collections.sort(entries);

            for (final TocEntry entry : entries) {
                final String value = valueForXml(entry);
                final String title = StringUtils.isBlank(value) ? entry.getTitleForXml()
                        : wrapTitleIfNeeded(entry.getTitleForXml(), value);
                if (StringUtils.isNotEmpty(entry.getAuthorForXml())) {
                    builderContentXml.append(getXmlFile("odt/odtAuthor.xml.template")
                            .replace("{author}", entry.getAuthorForXml()));
                }

                if (StringUtils.isBlank(entry.getPageForXml()) && StringUtils.isBlank(entry.getVolumeForXml())) {
                    builderContentXml.append(getXmlFile("odt/odtEntryNoPageAndVolume.xml.template")
                            .replace("{title}", title));

                } else if (StringUtils.isNotBlank(entry.getPageForXml())
                        && StringUtils.isBlank(entry.getVolumeForXml())) {
                    builderContentXml.append(getXmlFile("odt/odtEntry.xml.template")
                            .replace("{title}", title).replace("{page}", entry.getPageForXml())
                            .replace("{issue}", ""));

                } else if (StringUtils.isBlank(entry.getPageForXml())
                        && StringUtils.isNotBlank(entry.getVolumeForXml())) {
                    builderContentXml.append(getXmlFile("odt/odtEntry.xml.template")
                            .replace("{title}", title).replace("{page}", "")
                            .replace("{issue}", entry.getVolumeForXml()));

                } else {
                    builderContentXml.append(getXmlFile("odt/odtEntry.xml.template")
                            .replace("{title}", title).replace("{page}", ", " + entry.getPageForXml())
                            .replace("{issue}", entry.getVolumeForXml()));
                }

                counter++;
            }
        }
        LOG.info("Exported {} entries to \"{}\"", counter, filepath);

        builderContentXml.append(getXmlFile("odt/odtSuffix.xml.template"));

        final byte[] zipBytes = BINARY_CACHE.computeIfAbsent(
                "odt/odtTemplate.zip", name -> {
                    try (java.io.InputStream stream = OdtExporter.class.getResourceAsStream("/" + name)) {
                        if (stream == null) {
                            throw new ToccerException("ODT template resource not found on classpath: " + name);
                        }
                        return stream.readAllBytes();
                    } catch (IOException e) {
                        throw new ToccerException("Could not read ODT template resource: " + name, e);
                    }
                });

        File tempFile = null;
        try {
            tempFile = File.createTempFile("odtTemplate", "toccer");
            tempFile.deleteOnExit();
            Files.write(tempFile.toPath(), zipBytes);
        } catch (IOException e1) {
            throw new ToccerException("Could not write the ODT template to a temporary file: "
                    + e1.getMessage(), e1);
        }

        final String stylesXml = getXmlFile("odt/styles.xml.template")
                .replace("{labelNameOfPublication}", labelNameOfPublication)
                .replace("{issuePageTabStopPosition}", issuePageTabStop(entriesByCategory));

        final Map<String, String> env = new HashMap<>();
        env.put("create", "true");
        final URI uri = URI.create("jar:" + Paths.get(tempFile.getAbsolutePath()).toUri());
        try (FileSystem fs = FileSystems.newFileSystem(uri, env)) {
            Path nf = fs.getPath("content.xml");
            try (Writer writer = Files.newBufferedWriter(nf, StandardCharsets.UTF_8, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.CREATE)) {
                writer.write(builderContentXml.toString());
            }

            nf = fs.getPath("styles.xml");
            try (Writer writer = Files.newBufferedWriter(nf, StandardCharsets.UTF_8, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.CREATE)) {
                writer.write(stylesXml);
            }

        } catch (IOException e) {
            throw new ToccerException("Could not update content inside the ODT document: " + e.getMessage(), e);
        }
        final Path target = Paths.get(filepath);
        try {
            Files.deleteIfExists(target);
            Files.copy(Paths.get(tempFile.getAbsolutePath()), target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new ToccerException("Could not write the ODT output file: " + target + " (" + e.getMessage() + ")",
                    e);
        }
    }

    /**
     * Builds the issue/page value string exactly as it is rendered for the
     * entry, or an empty string when the entry carries neither page nor
     * volume, so column width and line breaks can be planned from it.
     * @param entry the entry whose rendered value should be built
     * @return the rendered issue/page value, or an empty string
     */
    private static String valueForXml(final TocEntry entry) {
        final boolean hasPage = StringUtils.isNotBlank(entry.getPageForXml());
        final boolean hasVolume = StringUtils.isNotBlank(entry.getVolumeForXml());
        if (!hasPage && !hasVolume) {
            return "";
        }
        if (!hasVolume) {
            return entry.getPageForXml();
        }
        if (!hasPage) {
            return entry.getVolumeForXml();
        }
        return entry.getVolumeForXml() + ", " + entry.getPageForXml();
    }

    /**
     * Estimates the rendered width in centimetres. Bold digits count wider
     * than letters and spaces narrower; the estimate only has to be good
     * enough to place line breaks and size the value column.
     * @param text the string to measure
     * @return the estimated rendered width in centimetres
     */
    private static double estimateWidthCm(final String text) {
        double width = 0.0;
        for (final char c : text.toCharArray()) {
            if (c >= '0' && c <= '9') {
                width += DIGIT_WIDTH_CM;
            } else if (c == '-') {
                width += DASH_WIDTH_CM;
            } else if (c == ',') {
                width += COMMA_WIDTH_CM;
            } else if (c == ' ' || c == '\u00A0') {
                width += SPACE_WIDTH_CM;
            } else {
                width += LETTER_WIDTH_CM;
            }
        }
        return width;
    }

    /**
     * Positions the dotted tab stop of the value column from the widest
     * value in the document: as narrow as needed, but wide enough that no
     * value wraps onto a second line.
     * @param entriesByCategory all entries, grouped by category
     * @return the tab-stop position as a centimetre string
     */
    private static String issuePageTabStop(final Map<String, List<TocEntry>> entriesByCategory) {
        double widest = 0.0;
        for (final List<TocEntry> entries : entriesByCategory.values()) {
            for (final TocEntry entry : entries) {
                widest = Math.max(widest, estimateWidthCm(valueForXml(entry)));
            }
        }
        final double position = Math.min(TAB_STOP_MAX_CM, LINE_WIDTH_CM - widest - TAB_STOP_MARGIN_CM);
        return String.format(Locale.ROOT, "%.1fcm", position);
    }

    /**
     * Breaks a title at word boundaries until title plus value fit on one
     * rendered line, so the value column is never pushed onto a line of its
     * own (the "value alone on line two" export defect).
     * @param title the title text to break
     * @param value the value string that follows the title
     * @return the title, possibly with explicit line breaks
     */
    private static String wrapTitleIfNeeded(final String title, final String value) {
        final double limit = LINE_WIDTH_CM - WIDTH_SLACK_CM - ENTRY_INDENT_CM - estimateWidthCm(value);
        String current = title;
        int guards = 0;
        while (guards++ < MAX_EXPLICIT_BREAKS && estimateWidthCm(current) > limit && hasWordBoundary(current)) {
            final int at = nearestWordBoundary(current);
            current = current.substring(0, at) + "<text:line-break/>" + current.substring(at + 1);
        }
        return current;
    }

    private static boolean hasWordBoundary(final String text) {
        return text.indexOf(' ') >= 0 || text.indexOf('\u00A0') >= 0;
    }

    /**
     * Index of the whitespace character closest to the middle of the text,
     * i.e. where a break keeps both halves readable.
     * @param text the string to scan
     * @return the index of the most central whitespace character
     */
    private static int nearestWordBoundary(final String text) {
        int best = -1;
        final int middle = text.length() / 2;
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            if (c == ' ' || c == '\u00A0') {
                if (best < 0 || Math.abs(i - middle) < Math.abs(best - middle)) {
                    best = i;
                }
            }
        }
        return best < 0 ? middle : best;
    }

    private String getXmlFile(String xmlFile) {
        return TEMPLATE_CACHE.computeIfAbsent(xmlFile, OdtExporter::readXmlFile);
    }

    private static String readXmlFile(String xmlFile) {
        try (java.io.InputStream stream = OdtExporter.class.getResourceAsStream("/" + xmlFile)) {
            if (stream == null) {
                throw new ToccerException("ODT template resource not found on classpath: " + xmlFile);
            }
            final byte[] encoded = stream.readAllBytes();
            return new String(encoded, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ToccerException("Could not read ODT template resource: " + xmlFile, e);
        }
    }
}
