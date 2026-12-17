package io.github.amarz45.findanything.indexing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Runs the real forked parser on the test corpus; the facts come from testdata/FACTS.md. */
class IsolatedTextExtractorTest {

    static final Path CORPUS = Path.of("testdata", "corpus").toAbsolutePath();

    static IsolatedTextExtractor extractor;

    @BeforeAll
    static void startExtractor() throws Exception {
        Path home = Path.of(System.getenv("FINDANY_HOME"), "extractor-test");
        extractor = new IsolatedTextExtractor(home, Duration.ofSeconds(120), 1024L * 1024 * 1024);
    }

    @AfterAll
    static void stopExtractor() throws Exception {
        extractor.close();
    }

    @Test
    void pdfPagesAreNumbered() throws Exception {
        ExtractedDocument lease = extractor.extract(CORPUS.resolve("housing/lease-2025-2026.pdf"));
        assertThat(lease.contentType()).isEqualTo("application/pdf");
        assertThat(lease.numberedPages()).isTrue();
        assertThat(lease.truncated()).isFalse();
        assertThat(lease.pages()).hasSizeGreaterThanOrEqualTo(3);
        assertThat(lease.pages().get(0)).contains("1,850");
        assertThat(lease.pages().get(1)).contains("August 31, 2026");
    }

    @Test
    void slidesComeInDeckOrderWithTheirNotes() throws Exception {
        ExtractedDocument lecture =
                extractor.extract(CORPUS.resolve("school/lecture-week-03-sorting.pptx"));
        assertThat(lecture.numberedPages()).isTrue();
        assertThat(lecture.pages()).hasSize(12);
        assertThat(lecture.pages().get(9)).containsIgnoringCase("merge sort").contains("n log n");

        ExtractedDocument coop =
                extractor.extract(CORPUS.resolve("school/coop-info-session-fall-2025.pptx"));
        assertThat(coop.pages().get(3)).contains("November 3, 2025");
        assertThat(coop.pages().get(4)).contains("résumé");
    }

    @Test
    void aFileLongerThanTheWriteLimitIsTruncatedNotRejected(@TempDir Path folder) throws Exception {
        // Lines of 100 characters until the text is 10% over the limit.
        Path huge = folder.resolve("huge.txt");
        String line = "x".repeat(99) + "\n";
        int lines = IsolatedTextExtractor.WRITE_LIMIT_CHARS / line.length() * 11 / 10;
        try (Writer out = Files.newBufferedWriter(huge)) {
            out.write("BEGINNING\n");
            for (int i = 0; i < lines; i++) {
                out.write(line);
            }
            out.write("END\n");
        }

        ExtractedDocument document = extractor.extract(huge);

        assertThat(document.truncated()).isTrue();
        String text = String.join("", document.pages());
        assertThat(text).startsWith("BEGINNING").doesNotContain("END");
        assertThat(text.length())
                .isBetween(
                        IsolatedTextExtractor.WRITE_LIMIT_CHARS * 9 / 10,
                        IsolatedTextExtractor.WRITE_LIMIT_CHARS);
    }

    @Test
    void aParseThatTakesLongerThanTheLimitFailsWithTheTimeout(@TempDir Path home) throws Exception {
        // No file parses in a millisecond, so this limit is always exceeded.
        try (IsolatedTextExtractor impatient =
                new IsolatedTextExtractor(home, Duration.ofMillis(1), 1024L * 1024 * 1024)) {
            assertThatThrownBy(
                            () ->
                                    impatient.extract(
                                            CORPUS.resolve("school/lecture-week-03-sorting.pptx")))
                    .isInstanceOf(ExtractionException.class)
                    .hasMessageStartingWith("the parser took longer than ");
        }
    }

    @Test
    void aParserThatCannotStartFailsTheFileWithAReason(@TempDir Path home) throws Exception {
        // The JVM refuses to start with a 1 MB heap, so the parser's process never comes up.
        try (IsolatedTextExtractor broken =
                new IsolatedTextExtractor(home, Duration.ofSeconds(120), 1024L * 1024)) {
            assertThatThrownBy(() -> broken.extract(CORPUS.resolve("notes/dentist.txt")))
                    .isInstanceOf(ExtractionException.class)
                    .hasMessageStartingWith("the parser failed: ");
        }
    }

    @Test
    void formatsWithoutPagesGiveOneUnnumberedPage() throws Exception {
        ExtractedDocument docx =
                extractor.extract(CORPUS.resolve("school/assignment-2-report.docx"));
        assertThat(docx.numberedPages()).isFalse();
        assertThat(docx.pages()).hasSize(1);
        assertThat(docx.pages().get(0)).contains("Insertion sort");

        ExtractedDocument markdown =
                extractor.extract(CORPUS.resolve("work/team-meeting-2026-03-12.md"));
        assertThat(markdown.contentType()).isEqualTo("text/markdown");
        assertThat(markdown.pages().get(0)).contains("April 20, 2026");

        ExtractedDocument text = extractor.extract(CORPUS.resolve("work/project-budget-2026.txt"));
        assertThat(text.pages().get(0)).contains("48,500");
    }

    @Test
    void unsupportedFormatsAreReportedWithoutParsing() {
        assertThatThrownBy(() -> extractor.extract(CORPUS.resolve("edge/photo.png")))
                .isInstanceOf(UnsupportedFormatException.class)
                .hasMessageContaining("image/png");
        assertThatThrownBy(() -> extractor.extract(CORPUS.resolve("edge/data.csv")))
                .isInstanceOf(UnsupportedFormatException.class)
                .hasMessageContaining("text/csv");
    }

    @Test
    void unreadableFilesFailWithAReason() {
        assertThatThrownBy(() -> extractor.extract(CORPUS.resolve("edge/password-protected.pdf")))
                .isInstanceOf(ExtractionException.class)
                .hasMessageContaining("password");
        assertThatThrownBy(() -> extractor.extract(CORPUS.resolve("edge/empty.txt")))
                .isInstanceOf(ExtractionException.class);
    }

    @Test
    void filesWithNoTextLayerGiveEmptyPagesWithoutAnError() throws Exception {
        assertThat(extractor.extract(CORPUS.resolve("edge/scanned-receipt.pdf")).hasNoText())
                .isTrue();
        assertThat(extractor.extract(CORPUS.resolve("edge/truncated.pdf")).hasNoText()).isTrue();
    }

    @Test
    void missingFilesAreAnIoError() {
        assertThatThrownBy(() -> extractor.extract(CORPUS.resolve("edge/does-not-exist.pdf")))
                .isInstanceOf(java.io.IOException.class);
    }
}
