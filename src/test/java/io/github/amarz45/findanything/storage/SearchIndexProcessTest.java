package io.github.amarz45.findanything.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * One process owns the index, across real processes. {@link SearchIndexTest} opens the index twice
 * in one JVM; here the other side is a separate JVM ({@link IndexOwnerProcess}), as when the GUI is
 * open and a {@code findany} command runs, so the operating system's file lock is what decides.
 */
@Timeout(120)
class SearchIndexProcessTest {

    @TempDir Path folder;

    /** The other process, and the lines it prints. */
    static final class OtherProcess implements AutoCloseable {
        final Process process;
        final BufferedReader out;
        final PrintWriter in;

        OtherProcess(Path index) throws IOException {
            Path java = Path.of(System.getProperty("java.home"), "bin", "java");
            process =
                    new ProcessBuilder(
                                    java.toString(),
                                    "--enable-native-access=ALL-UNNAMED",
                                    "-cp",
                                    System.getProperty("java.class.path"),
                                    IndexOwnerProcess.class.getName(),
                                    index.toString())
                            .redirectError(ProcessBuilder.Redirect.INHERIT)
                            .start();
            out =
                    new BufferedReader(
                            new InputStreamReader(
                                    process.getInputStream(), StandardCharsets.UTF_8));
            in = new PrintWriter(process.getOutputStream(), true, StandardCharsets.UTF_8);
        }

        /** The first line: the mode the other process opened the index in. */
        String mode() throws IOException {
            return out.readLine();
        }

        String send(String command) throws IOException {
            in.println(command);
            return out.readLine();
        }

        /** Ends its input, so it closes the index and exits; returns its exit code. */
        int finish() throws InterruptedException {
            in.close();
            assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
            return process.exitValue();
        }

        @Override
        public void close() {
            process.destroyForcibly();
        }
    }

    static IndexedFile file(String word) {
        return new IndexedFile(
                Path.of("data", word + ".txt").toAbsolutePath(),
                "txt",
                word.length(),
                Instant.EPOCH,
                "hash of " + word,
                ExtractionStatus.OK);
    }

    @Test
    void whileAnotherProcessOwnsTheIndexThisOneOnlyReadsWhatItCommits() throws Exception {
        Path index = folder.resolve("index");
        try (OtherProcess owner = new OtherProcess(index)) {
            assertThat(owner.mode()).isEqualTo("MODE WRITER");

            try (SearchIndex reader = SearchIndex.open(index)) {
                assertThat(reader.getMode()).isEqualTo(IndexMode.READ_ONLY);
                assertThatThrownBy(
                                () ->
                                        reader.put(
                                                file("mine"),
                                                List.of(new Chunk(0, 0, "mine", new float[0]))))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("read-only");

                assertThat(owner.send("put budget")).isEqualTo("OK");
                reader.refresh();
                assertThat(reader.keywordSearch("budget", SearchFilters.NONE, 5)).hasSize(1);
            }
            assertThat(owner.finish()).isZero();
        }
    }

    @Test
    void whileThisProcessOwnsTheIndexAnotherOneOnlyReadsWhatThisOneCommits() throws Exception {
        Path index = folder.resolve("index");
        try (SearchIndex writer = SearchIndex.open(index);
                OtherProcess reader = new OtherProcess(index)) {
            assertThat(writer.getMode()).isEqualTo(IndexMode.WRITER);
            assertThat(reader.mode()).isEqualTo("MODE READ_ONLY");

            writer.put(file("budget"), List.of(new Chunk(0, 0, "budget", new float[0])));
            assertThat(reader.send("refresh")).isEqualTo("FILES 0"); // not committed yet
            writer.commit();
            assertThat(reader.send("refresh")).isEqualTo("FILES 1");
            assertThat(reader.finish()).isZero();
        }
    }

    @Test
    void whenTheOwnerExitsTheNextProcessOwnsTheIndexWithEverythingItCommitted() throws Exception {
        Path index = folder.resolve("index");
        try (OtherProcess owner = new OtherProcess(index)) {
            assertThat(owner.mode()).isEqualTo("MODE WRITER");
            assertThat(owner.send("put budget")).isEqualTo("OK");
            assertThat(owner.finish()).isZero();
        }

        try (SearchIndex next = SearchIndex.open(index)) {
            assertThat(next.getMode()).isEqualTo(IndexMode.WRITER);
            assertThat(next.countFiles()).isEqualTo(1);
        }
    }

    @Test
    void whenTheOwnerIsKilledItsLeftoverLockFileDoesNotBlockTheNextProcess() throws Exception {
        Path index = folder.resolve("index");
        try (OtherProcess owner = new OtherProcess(index)) {
            assertThat(owner.mode()).isEqualTo("MODE WRITER");
            assertThat(owner.send("put budget")).isEqualTo("OK");

            // A crash: no chance to close the index or release the lock.
            owner.process.destroyForcibly();
            assertThat(owner.process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        }
        // The lock file is still there; the operating system released the lock itself.
        assertThat(index.resolve("write.lock")).exists();
        assertThat(Files.size(index.resolve("write.lock"))).isZero();

        try (SearchIndex next = SearchIndex.open(index)) {
            assertThat(next.getMode()).isEqualTo(IndexMode.WRITER);
            // What the killed process committed survived it.
            assertThat(next.countFiles()).isEqualTo(1);
        }
    }
}
