package io.github.amarz45.findanything.storage;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

/**
 * A second process for {@link SearchIndexProcessTest}, started in its own JVM. It opens the index
 * in the folder given as its argument and prints {@code MODE WRITER} or {@code MODE READ_ONLY}.
 * Then it follows one command per line on standard input until the input ends:
 *
 * <ul>
 *   <li>{@code put <word>}: stores a file whose text is the word, commits, and prints {@code OK}.
 *   <li>{@code refresh}: refreshes and prints {@code FILES <n>}, the number of files it sees.
 * </ul>
 *
 * At the end of the input it closes the index, releasing the lock if it held it.
 */
public final class IndexOwnerProcess {

    private IndexOwnerProcess() {}

    public static void main(String[] args) throws Exception {
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        try (SearchIndex index = SearchIndex.open(Path.of(args[0]));
                BufferedReader in =
                        new BufferedReader(
                                new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            out.println("MODE " + index.getMode());
            String line;
            while ((line = in.readLine()) != null) {
                if (line.startsWith("put ")) {
                    String word = line.substring("put ".length());
                    index.put(
                            new IndexedFile(
                                    Path.of("data", word + ".txt").toAbsolutePath(),
                                    "txt",
                                    word.length(),
                                    Instant.EPOCH,
                                    "hash of " + word,
                                    ExtractionStatus.OK),
                            List.of(new Chunk(0, 0, word, new float[0])));
                    index.commit();
                    out.println("OK");
                } else if (line.equals("refresh")) {
                    index.refresh();
                    out.println("FILES " + index.countFiles());
                }
            }
        }
    }
}
