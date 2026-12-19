package io.github.amarz45.findanything.indexing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.amarz45.findanything.config.IndexConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What the watcher records for a change. Most tests call its methods directly, so they don't wait
 * for the operating system to report one; the "real watcher" tests do, through the library.
 */
class FileWatcherTest {

    @TempDir Path home;
    Path docs;
    IndexConfig config;
    ChangeQueue queue;
    FileWatcher fileWatcher;

    @BeforeEach
    void setUp() throws Exception {
        docs = home.resolve("docs");
        Files.createDirectories(docs);
        config = new IndexConfig(home.resolve("app"));
        config.addFolder(docs);
        queue = new ChangeQueue(Duration.ZERO);
        fileWatcher = new FileWatcher(config, queue);
    }

    Path next() throws InterruptedException {
        return queue.takeReady(Duration.ZERO);
    }

    @Test
    void aChangedFileIsRecorded() throws Exception {
        fileWatcher.onChange(docs.resolve("sub/notes.txt"), false, false);
        assertThat(next()).isEqualTo(docs.resolve("sub/notes.txt"));
        assertThat(queue.size()).isZero();
    }

    @Test
    void aDeletedFileIsRecorded() throws Exception {
        fileWatcher.onChange(docs.resolve("gone.txt"), false, true);
        assertThat(next()).isEqualTo(docs.resolve("gone.txt"));
    }

    @Test
    void anExcludedFileIsIgnored() {
        fileWatcher.onChange(docs.resolve("scratch.tmp"), false, false);
        fileWatcher.onChange(docs.resolve(".ssh/id_ed25519"), false, false);
        fileWatcher.onChange(docs.resolve("node_modules/package/readme.md"), false, true);
        assertThat(queue.size()).isZero();
    }

    @Test
    void aFileOutsideEverySearchFolderIsIgnored() {
        fileWatcher.onChange(home.resolve("elsewhere/notes.txt"), false, false);
        assertThat(queue.size()).isZero();
    }

    @Test
    void aCreatedOrChangedFolderIsIgnoredAndADeletedOneIsRecorded() throws Exception {
        fileWatcher.onChange(docs.resolve("sub"), true, false);
        assertThat(queue.size()).isZero();
        fileWatcher.onChange(docs.resolve("sub"), true, true);
        assertThat(next()).isEqualTo(docs.resolve("sub"));
    }

    /**
     * Takes paths from the queue until this one comes, and fails if it doesn't come within a
     * minute. The operating system reports changes after a moment, so the test waits for each one
     * rather than assuming how long it takes; it never checks that something did not happen.
     */
    void awaitRecorded(Path expected) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofMinutes(1).toNanos();
        List<Path> seen = new ArrayList<>();
        while (System.nanoTime() < deadline) {
            Path next = queue.takeReady(Duration.ofMillis(200));
            if (expected.equals(next)) {
                return;
            }
            if (next != null) {
                seen.add(next);
            }
        }
        throw new AssertionError(expected + " was not recorded; recorded instead: " + seen);
    }

    @Test
    void theRealWatcherRecordsFilesCreatedChangedAndDeletedInAWatchedFolder() throws Exception {
        // A different file for each kind of change, so no step is satisfied by an event that an
        // earlier step caused (creating a file can be reported as a creation and a change).
        Path changed = docs.resolve("sub/changed.txt");
        Path deleted = docs.resolve("sub/deleted.txt");
        Files.createDirectories(docs.resolve("sub"));
        Files.writeString(changed, "Dentist appointment on March 4.");
        Files.writeString(deleted, "Old notes.");
        fileWatcher.start();
        try {
            // The folder is offered once it is registered, so later changes can't be missed.
            awaitRecorded(docs);

            Path created = docs.resolve("sub/created.txt");
            Files.writeString(created, "New notes.");
            awaitRecorded(created);

            Files.writeString(changed, "Dentist moved to March 11.");
            awaitRecorded(changed);

            Files.delete(deleted);
            awaitRecorded(deleted);
        } finally {
            fileWatcher.stop();
        }
    }

    @Test
    void aFolderAddedWhileWatchingIsWatchedUntilItIsUnwatched() throws Exception {
        fileWatcher.start();
        try {
            awaitRecorded(docs);
            Path other = home.resolve("other");
            Files.createDirectories(other);
            config.addFolder(other); // what adding a search folder does first
            fileWatcher.watch(other);
            awaitRecorded(other);

            Path plan = other.resolve("plan.txt");
            Files.writeString(plan, "A plan for the spring.");
            awaitRecorded(plan);

            fileWatcher.unwatch(other);
            fileWatcher.unwatch(other); // unwatching twice does nothing
        } finally {
            fileWatcher.stop();
            fileWatcher.stop(); // stopping twice does nothing
        }
    }

    @Test
    void theWatcherMustBeStartedOnceBeforeAFolderIsWatched() throws Exception {
        assertThatThrownBy(() -> fileWatcher.watch(docs))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not started");
        fileWatcher.start();
        try {
            assertThatThrownBy(() -> fileWatcher.start())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("already started");
        } finally {
            fileWatcher.stop();
        }
    }

    @Test
    void lostEventsRecordTheWholeSearchFolder() throws Exception {
        fileWatcher.onOverflow(docs);
        assertThat(next()).isEqualTo(docs);
    }
}
