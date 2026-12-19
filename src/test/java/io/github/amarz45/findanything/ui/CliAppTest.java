package io.github.amarz45.findanything.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.amarz45.findanything.agent.ConversationStore;
import io.github.amarz45.findanything.config.IndexConfig;
import io.github.amarz45.findanything.config.SettingsStore;
import io.github.amarz45.findanything.core.FindAnythingService;
import io.github.amarz45.findanything.indexing.ChangeQueue;
import io.github.amarz45.findanything.indexing.Chunker;
import io.github.amarz45.findanything.indexing.ExtractedDocument;
import io.github.amarz45.findanything.indexing.ScriptedExtractor;
import io.github.amarz45.findanything.llm.LlmClient;
import io.github.amarz45.findanything.llm.LlmException;
import io.github.amarz45.findanything.llm.LlmRequest;
import io.github.amarz45.findanything.llm.LlmResponse;
import io.github.amarz45.findanything.llm.Message;
import io.github.amarz45.findanything.llm.ScriptedLlmClient;
import io.github.amarz45.findanything.llm.ScriptedLlmClientFactory;
import io.github.amarz45.findanything.llm.ToolCall;
import io.github.amarz45.findanything.privacy.CardNumberPattern;
import io.github.amarz45.findanything.privacy.RedactionResult;
import io.github.amarz45.findanything.privacy.Redactor;
import io.github.amarz45.findanything.privacy.SinPattern;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class CliAppTest {

    @TempDir Path home;
    Path docs;
    FindAnythingService service;
    CliApp app;

    @BeforeEach
    void setUp() throws Exception {
        docs = home.resolve("docs");
        Files.createDirectories(docs);
        Files.writeString(docs.resolve("dentist.txt"), "Dentist appointment on March 4, 2026.");
        Files.writeString(
                docs.resolve("lecture.pdf"), "Slide one.\fMerge sort runs in O(n log n) time.");
        Files.writeString(docs.resolve("photo.bin"), "binary");
        Files.writeString(docs.resolve("corrupt.txt"), "bad");
        service =
                service(
                        home.resolve("app"),
                        new ScriptedLlmClientFactory(
                                new ScriptedLlmClient(new LlmResponse("OK", List.of()))));
        app = new CliApp(service);
    }

    /** The environment a user gets after copying .env.example and filling it in. */
    static final Map<String, String> ENV =
            Map.of(
                    "OPENROUTER_API_KEY", "sk-or-test-key",
                    "OPENROUTER_MODEL", "vendor/model",
                    "OLLAMA_MODEL", "llama");

    /** A service whose model is scripted; the facade shares the factory's privacy objects. */
    static FindAnythingService service(Path appData, ScriptedLlmClientFactory factory)
            throws Exception {
        // The dentist note and this query are close in meaning and share no word.
        return service(
                appData,
                factory,
                new io.github.amarz45.findanything.embedding.ScriptedEmbeddingModel()
                        .with("Dentist appointment on March 4, 2026.", 1, 0)
                        .with("teeth checkup", 0.9f, 0.1f));
    }

    /** The same, with the embedding model a test wants (a failing one, say). */
    static FindAnythingService service(
            Path appData,
            ScriptedLlmClientFactory factory,
            io.github.amarz45.findanything.embedding.EmbeddingModel embeddingModel)
            throws Exception {
        SettingsStore store = new SettingsStore(appData.resolve("settings.json"), ENV);
        IndexConfig config = store.loadIndexConfig();
        // What the composition root does: the saved policy and toggles apply from the start.
        store.loadFolderPolicy()
                .getLocalOnlyFolders()
                .forEach(folder -> factory.folderPolicy.setLocalOnly(folder, true));
        store.loadDisabledRedactionCategories()
                .forEach(category -> factory.redactor.setCategoryEnabled(category, false));
        return new FindAnythingService(
                config,
                store,
                factory,
                factory.folderPolicy,
                factory.redactor,
                factory.privacyLog,
                new ConversationStore(appData.resolve("conversations"), store),
                new ScriptedExtractor(),
                new Chunker(300),
                embeddingModel,
                new ChangeQueue(Duration.ZERO),
                appData.resolve("index"),
                Executors.newFixedThreadPool(2),
                Clock.systemDefaultZone());
    }

    @AfterEach
    void tearDown() throws Exception {
        service.close();
    }

    /** Replaces the service with one whose model is this scripted client. */
    void useModel(ScriptedLlmClient client) throws Exception {
        service.close();
        service = service(home.resolve("app"), new ScriptedLlmClientFactory(client));
        app = new CliApp(service);
    }

    static LlmResponse calls(String tool, Map<String, Object> arguments) {
        return new LlmResponse("", List.of(new ToolCall("call-1", tool, arguments)));
    }

    static LlmResponse says(String text) {
        return new LlmResponse(text, List.of());
    }

    @Test
    void askPrintsTheAnswerWithEachCitationMarked() throws Exception {
        Path lecture = docs.resolve("lecture.pdf");
        Path dentist = docs.resolve("dentist.txt");
        // A scripted client repeats its last reply, so each run gets a script of its own.
        Supplier<ScriptedLlmClient> script =
                () ->
                        new ScriptedLlmClient(
                                calls("search", Map.of("query", "merge sort")),
                                says(
                                        "Merge sort runs in O(n log n) time [1]. Your dentist"
                                                + " appointment is on March 11 [2].\n\n"
                                                + "CITATIONS:\n[1] file: "
                                                + lecture
                                                + "\npage: 2\n"
                                                + "quote: Merge sort runs in O(n log n) time.\n"
                                                + "[2] file: "
                                                + dentist
                                                + "\nquote: Dentist appointment on March 11,"
                                                + " 2026."));
        useModel(script.get());
        run("folders", "add", docs.toString());

        Run quiet = run("ask", "How", "fast", "is", "merge", "sort?");
        assertThat(quiet.exitCode()).isZero();
        assertThat(quiet.err()).isEmpty();
        assertThat(quiet.out())
                .startsWith("Merge sort runs in O(n log n) time [1].")
                .contains("Sources:")
                .contains("[1] [✓] " + lecture + ", page 2 (verified)")
                .contains("    \"Merge sort runs in O(n log n) time.\"")
                .contains("[2] [?] " + dentist + " (unverified: the quote was not found there)")
                .contains("1 of 2 citations could not be verified.")
                .doesNotContain("CITATIONS:")
                .doesNotContain("Files:");

        useModel(script.get());
        Run verbose = run("ask", "--verbose", "How fast is merge sort?");
        assertThat(verbose.exitCode()).isZero();
        assertThat(verbose.err())
                .contains("Step 1: asking the model")
                .contains("Step 1: search(query=\"merge sort\")")
                .contains("Step 1: search returned: ");
        assertThat(verbose.out()).doesNotContain("Step 1");

        Run noRequest = run("ask");
        assertThat(noRequest.exitCode()).isEqualTo(2);
        assertThat(noRequest.err()).contains("<request>");
    }

    @Test
    void askJsonGivesTheTraceAndContinueKeepsTheConversation() throws Exception {
        Path lecture = docs.resolve("lecture.pdf");
        ScriptedLlmClient client =
                new ScriptedLlmClient(
                        calls("search", Map.of("query", "merge sort", "limit", 3)),
                        says(
                                "It runs in O(n log n) time [1].\n\nCITATIONS:\n[1] file: "
                                        + lecture
                                        + "\npage: 2\nquote: Merge sort runs in O(n log n) time."),
                        says("Which file do you mean?"));
        useModel(client);
        run("folders", "add", docs.toString());

        Run none = run("ask", "--continue", "And the second one?");
        assertThat(none.exitCode()).isEqualTo(1);
        assertThat(none.err()).contains("There is no conversation to continue.");

        Run first = run("ask", "--json", "How fast is merge sort?");
        assertThat(first.exitCode()).isZero();
        JsonNode json = new ObjectMapper().readTree(first.out());
        assertThat(json.get("request").asText()).isEqualTo("How fast is merge sort?");
        assertThat(json.get("answer").asText()).isEqualTo("It runs in O(n log n) time [1].");
        assertThat(json.get("verified").asBoolean()).isTrue();
        assertThat(json.get("fallback").asBoolean()).isFalse();
        assertThat(json.get("model").get("backend").asText()).isEqualTo("cloud");
        assertThat(json.get("model").get("name").asText()).isEqualTo("vendor/model");
        assertThat(first.out()).doesNotContain("sk-or");
        JsonNode citation = json.get("citations").get(0);
        assertThat(citation.get("number").asInt()).isEqualTo(1);
        assertThat(citation.get("file").asText()).isEqualTo(lecture.toString());
        assertThat(citation.get("page").asInt()).isEqualTo(2);
        assertThat(citation.get("quote").asText()).isEqualTo("Merge sort runs in O(n log n) time.");
        assertThat(citation.get("status").asText()).isEqualTo("verified");
        assertThat(json.get("sourceFiles")).hasSize(1);
        assertThat(json.get("sourceFiles").get(0).asText()).isEqualTo(lecture.toString());
        assertThat(json.get("notices")).isEmpty();
        assertThat(json.get("toolCalls")).hasSize(1);
        assertThat(json.get("toolCalls").get(0).get("name").asText()).isEqualTo("search");
        assertThat(json.get("toolCalls").get(0).get("arguments").get("query").asText())
                .isEqualTo("merge sort");
        assertThat(json.get("toolCalls").get(0).get("arguments").get("limit").asInt()).isEqualTo(3);

        Run followUp = run("ask", "--continue", "--json", "And the second one?");
        assertThat(followUp.exitCode()).isZero();
        JsonNode second = new ObjectMapper().readTree(followUp.out());
        assertThat(second.get("conversation").asText())
                .isEqualTo(json.get("conversation").asText());
        assertThat(second.get("answer").asText()).isEqualTo("Which file do you mean?");
        assertThat(second.get("verified").asBoolean()).isFalse();
        assertThat(second.get("citations")).isEmpty();
        // Only this request's calls are listed, not the conversation's earlier ones.
        assertThat(second.get("toolCalls")).isEmpty();
        // The model was sent the first exchange again, then the follow-up.
        assertThat(client.requests.get(2).messages())
                .extracting(Message::content)
                .contains("How fast is merge sort?")
                .last()
                .isEqualTo("And the second one?");
        try (Stream<Path> saved = Files.list(home.resolve("app/conversations"))) {
            assertThat(saved).hasSize(1);
        }
    }

    @Test
    void askFallsBackToInstantSearchWhenTheModelIsUnavailable() throws Exception {
        useModel(new ScriptedLlmClient(new LlmException("Can't reach OpenRouter.")));
        run("folders", "add", docs.toString());

        Run plain = run("ask", "merge sort speed");
        assertThat(plain.exitCode()).isZero();
        assertThat(plain.out())
                .startsWith("The model is unavailable, so there is no answer.")
                .contains("Files:")
                .contains("1. " + docs.resolve("lecture.pdf"))
                .contains("page 2: Merge sort runs")
                .contains("Note: The model is unavailable: Can't reach OpenRouter.");

        JsonNode json = new ObjectMapper().readTree(run("ask", "--json", "merge sort").out());
        assertThat(json.get("fallback").asBoolean()).isTrue();
        assertThat(json.get("verified").asBoolean()).isFalse();
        assertThat(json.get("sourceFiles").get(0).asText())
                .isEqualTo(docs.resolve("lecture.pdf").toString());
        assertThat(json.get("notices").get(0).asText())
                .isEqualTo("The model is unavailable: Can't reach OpenRouter.");
    }

    @Test
    void evalSessionAnswersEveryInputInOneConversation() throws Exception {
        Path lecture = docs.resolve("lecture.pdf");
        ScriptedLlmClient client =
                new ScriptedLlmClient(
                        calls("search", Map.of("query", "merge sort")),
                        says(
                                "It runs in O(n log n) time [1].\n\nCITATIONS:\n[1] file: "
                                        + lecture
                                        + "\npage: 2\nquote: Merge sort runs in O(n log n) time."),
                        says("Quicksort is not in your files — only merge sort is."));
        useModel(client);
        run("folders", "add", docs.toString());

        Run session =
                runWithInput(
                        """
                        {"id":"1","input":"How fast is merge sort?","otlp":{}}

                        {"id":"2","input":"And quicksort?","otlp":{}}
                        """,
                        "--eval-session");

        assertThat(session.exitCode()).isZero();
        List<String> lines = session.out().lines().toList();
        assertThat(lines).hasSize(2);
        ObjectMapper mapper = new ObjectMapper();
        JsonNode first = mapper.readTree(lines.get(0));
        assertThat(first.get("id").asText()).isEqualTo("1");
        assertThat(first.get("output").asText())
                .startsWith("It runs in O(n log n) time [1].")
                .contains("[1] [✓] " + lecture + ", page 2 (verified)")
                .doesNotContain("CITATIONS:");
        assertThat(first.get("telemetry_export_ok").asBoolean()).isFalse();
        JsonNode second = mapper.readTree(lines.get(1));
        assertThat(second.get("id").asText()).isEqualTo("2");
        assertThat(second.get("output").asText())
                .isEqualTo("Quicksort is not in your files — only merge sort is.");
        // Non-ASCII is escaped, so the line is plain ASCII whatever the console's encoding.
        assertThat(lines.get(1)).contains("\\u2014").isASCII();
        // The follow-up was sent with the first exchange: one conversation for the session.
        assertThat(client.requests.get(2).messages())
                .extracting(Message::content)
                .contains("How fast is merge sort?")
                .last()
                .isEqualTo("And quicksort?");
        // The agent's steps are diagnostics, on standard error only.
        assertThat(session.err()).contains("Step 1: search(query=\"merge sort\")");
    }

    @Test
    void evalSessionAnswersAnEmptyInputWithoutTheModel() throws Exception {
        ScriptedLlmClient client = new ScriptedLlmClient(says("unused"));
        useModel(client);

        Run session =
                runWithInput("{\"id\":\"7\",\"input\":\"  \",\"otlp\":{}}\n", "--eval-session");

        assertThat(session.exitCode()).isZero();
        JsonNode reply = new ObjectMapper().readTree(session.out());
        assertThat(reply.get("id").asText()).isEqualTo("7");
        assertThat(reply.get("output").asText()).startsWith("The request is empty.");
        assertThat(client.requests).isEmpty();
    }

    @Test
    void evalSessionFailsOnAnInvalidInputLine() {
        run("folders", "add", docs.toString());

        Run notJson = runWithInput("not json\n", "--eval-session");
        assertThat(notJson.exitCode()).isEqualTo(1);
        assertThat(notJson.out()).isEmpty();
        assertThat(notJson.err()).contains("An evaluation input is not valid JSON");

        Run noId = runWithInput("{\"input\":\"merge sort\"}\n", "--eval-session");
        assertThat(noId.exitCode()).isEqualTo(1);
        assertThat(noId.out()).isEmpty();
        assertThat(noId.err()).contains("needs a text \"id\" and a text \"input\"");
    }

    @Test
    void evalSessionStopsWithAnErrorWhenTheRunnerClosesItsOutput() throws Exception {
        // PrintWriter doesn't throw when its stream fails; it only records the error.
        Writer closedPipe =
                new Writer() {
                    @Override
                    public void write(char[] buffer, int offset, int length) throws IOException {
                        throw new IOException("Broken pipe");
                    }

                    @Override
                    public void flush() throws IOException {
                        throw new IOException("Broken pipe");
                    }

                    @Override
                    public void close() {}
                };
        StringWriter err = new StringWriter();

        int code =
                new CliApp(service)
                        .run(
                                new String[] {"--eval-session"},
                                new BufferedReader(
                                        new StringReader(
                                                "{\"id\":\"1\",\"input\":\"hi\",\"otlp\":{}}\n"
                                                        + "{\"id\":\"2\",\"input\":\"hi\",\"otlp\":{}}\n")),
                                new PrintWriter(closedPipe),
                                new PrintWriter(err, true));

        assertThat(code).isEqualTo(1);
        assertThat(err.toString()).contains("The evaluation runner closed standard output.");
    }

    @Test
    void evalSessionWithNoInputEndsCleanly() {
        Run empty = runWithInput("", "--eval-session");
        assertThat(empty.exitCode()).isZero();
        assertThat(empty.out()).isEmpty();
    }

    record Run(int exitCode, String out, String err) {}

    Run run(String... args) {
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        int code = app.run(args, new PrintWriter(out, true), new PrintWriter(err, true));
        return new Run(code, out.toString(), err.toString());
    }

    /**
     * As {@link #run(String...)}, with this text on standard input, through a new {@code CliApp} on
     * the same service, as each evaluation session is a process of its own.
     */
    Run runWithInput(String input, String... args) {
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        int code =
                new CliApp(service)
                        .run(
                                args,
                                new BufferedReader(new StringReader(input)),
                                new PrintWriter(out, true),
                                new PrintWriter(err, true));
        return new Run(code, out.toString(), err.toString());
    }

    @Test
    void noArgumentsPrintsHelp() {
        Run run = run();
        assertThat(run.exitCode()).isZero();
        assertThat(run.out())
                .contains("Usage: findany")
                .contains("folders")
                .contains("search")
                .contains("show");
        assertThat(run("folders").out()).contains("Usage: findany folders");
        assertThat(run("bogus").exitCode()).isEqualTo(2);
    }

    @Test
    void addsAFolderThenSearchesAndShows() {
        assertThat(run("folders", "list").out()).contains("No search folders yet");

        Run add = run("folders", "add", docs.toString());
        assertThat(add.exitCode()).isZero();
        assertThat(add.out())
                .contains("Added " + docs)
                .contains("Index up to date: 4 files, 1 failed.");
        assertThat(run("folders", "list").out()).contains(docs.toString());

        Run search = run("search", "merge", "sort");
        assertThat(search.exitCode()).isZero();
        assertThat(search.out())
                .contains("1. " + docs.resolve("lecture.pdf"))
                .contains("page 2: Merge sort runs");

        Run list = run("search");
        assertThat(list.out())
                .contains("dentist.txt")
                .contains("photo.bin")
                .contains("(indexed by name only)")
                .contains("(extraction failed)");

        Run show = run("show", docs.resolve("lecture.pdf").toString(), "--highlight", "n log n");
        assertThat(show.exitCode()).isZero();
        assertThat(show.out())
                .contains("[page 1]")
                .contains("[page 2]")
                .contains("O([[n log n]]) time");
        assertThat(show.err()).contains("1 match for \"n log n\"");

        // Not a phrase in the file, so each word is marked. "me" is also inside "Merge"; of two
        // overlapping matches only the first is marked, so the marks never nest.
        Run words = run("show", docs.resolve("lecture.pdf").toString(), "--highlight", "merge me");
        assertThat(words.exitCode()).isZero();
        assertThat(words.out())
                .contains("[[Merge]] sort runs in O(n log n) ti[[me]].")
                .doesNotContain("[[[[");

        Run metadataOnly = run("show", docs.resolve("photo.bin").toString());
        assertThat(metadataOnly.out()).contains("No extracted text (indexed by name only)");

        Run status = run("index", "status", "--failed");
        assertThat(status.out())
                .contains("Mode: writer")
                .contains("Files: 4 indexed, 1 failed, 0 pending")
                .contains("Embeddings: every passage has one")
                .contains("corrupt.txt");

        assertThat(run("search", "nothing-matches-this").out()).contains("No results.");
    }

    @Test
    void searchAlsoMatchesByMeaningUnlessKeywordOnly() {
        run("folders", "add", docs.toString());

        Run byMeaning = run("search", "teeth", "checkup");
        assertThat(byMeaning.exitCode()).isZero();
        assertThat(byMeaning.out()).contains("1. " + docs.resolve("dentist.txt"));
        assertThat(byMeaning.err()).isEmpty();

        assertThat(run("search", "teeth", "checkup", "--keyword-only").out())
                .contains("No results.");
        // The option holds for that one search only.
        assertThat(run("search", "teeth", "checkup").out()).contains("dentist.txt");
    }

    @Test
    @Timeout(60) // before the fix, the command waited forever for the dead worker
    void aCommandEndsWithAnErrorWhenTheIndexingWorkerStops() throws Exception {
        service.close();
        service =
                service(
                        home.resolve("app"),
                        new ScriptedLlmClientFactory(
                                new ScriptedLlmClient(new LlmResponse("OK", List.of()))),
                        new io.github.amarz45.findanything.embedding.EmbeddingModel() {
                            @Override
                            public List<float[]> embed(List<String> texts) {
                                throw new IllegalStateException("a bug in the embedding library");
                            }

                            @Override
                            public int getDimension() {
                                return io.github.amarz45.findanything.embedding
                                        .ScriptedEmbeddingModel.DIMENSION;
                            }
                        });
        app = new CliApp(service);

        Run add = run("folders", "add", docs.toString());

        assertThat(add.exitCode()).isEqualTo(1);
        assertThat(add.err())
                .contains(
                        "findany: The indexing worker stopped after an error (see above); the"
                                + " index may be out of date.");
    }

    @Test
    void aModelThatCannotBeLoadedLeavesKeywordSearchAndSaysWhatIsMissing() throws Exception {
        io.github.amarz45.findanything.embedding.ScriptedEmbeddingModel broken =
                new io.github.amarz45.findanything.embedding.ScriptedEmbeddingModel();
        broken.failWith("The embedding model could not be loaded: no native library");
        service.close();
        service =
                service(
                        home.resolve("broken"),
                        new ScriptedLlmClientFactory(
                                new ScriptedLlmClient(new LlmResponse("OK", List.of()))),
                        broken);
        app = new CliApp(service);

        // The command still finishes: the files are indexed and found by their words.
        assertThat(run("folders", "add", docs.toString()).exitCode()).isZero();
        Run search = run("search", "merge", "sort");
        assertThat(search.exitCode()).isZero();
        assertThat(search.out()).contains("1. " + docs.resolve("lecture.pdf"));
        assertThat(run("index", "status").out())
                .contains("State: idle")
                .contains("Embeddings: 3 passages without one (found by keywords only)");
    }

    @Test
    void searchNarrowsByTypeDateSizeAndLocation() throws Exception {
        Path school = Files.createDirectories(docs.resolve("school"));
        Files.writeString(school.resolve("essay.txt"), "An essay on merge sort. ".repeat(100));
        Files.setLastModifiedTime(
                docs.resolve("dentist.txt"),
                FileTime.from(
                        LocalDate.of(2024, 6, 15)
                                .atTime(12, 0)
                                .atZone(ZoneId.systemDefault())
                                .toInstant()));
        run("folders", "add", docs.toString());

        Run byType = run("search", "--type", "PDF,.txt");
        assertThat(byType.exitCode()).isZero();
        assertThat(byType.out())
                .contains("lecture.pdf", "dentist.txt", "corrupt.txt", "essay.txt")
                .doesNotContain("photo.bin");
        assertThat(run("search", "merge", "sort", "--type", "pdf").out())
                .contains("lecture.pdf")
                .doesNotContain("essay.txt");

        assertThat(run("search", "--before", "2024-12-31").out())
                .contains("1. " + docs.resolve("dentist.txt"))
                .doesNotContain("2. ");
        assertThat(run("search", "--after", "2025-01-01").out())
                .contains("lecture.pdf", "essay.txt")
                .doesNotContain("dentist.txt");
        assertThat(run("search", "--after", "2024-06-15", "--before", "2024-06-15").out())
                .contains("dentist.txt")
                .doesNotContain("lecture.pdf");

        assertThat(run("search", "--min-size", "1KB").out())
                .contains("1. " + school.resolve("essay.txt"))
                .doesNotContain("2. ");
        assertThat(run("search", "--max-size", "10").out())
                .contains("photo.bin", "corrupt.txt")
                .doesNotContain("dentist.txt", "essay.txt");

        assertThat(run("search", "--in", school.toString()).out())
                .contains("1. " + school.resolve("essay.txt"))
                .doesNotContain("2. ");
        assertThat(run("search", "merge", "--in", school.toString()).out())
                .contains("essay.txt")
                .doesNotContain("lecture.pdf");
    }

    @Test
    void searchRejectsFiltersThatMakeNoSense() {
        run("folders", "add", docs.toString());

        Run dates = run("search", "--after", "2026-12-01", "--before", "2026-01-01");
        assertThat(dates.exitCode()).isEqualTo(1);
        assertThat(dates.err())
                .contains("findany: The start date (2026-12-01) is after the end date");
        assertThat(dates.out()).isEmpty();

        Run sizes = run("search", "--min-size", "2MB", "--max-size", "1MB");
        assertThat(sizes.exitCode()).isEqualTo(1);
        assertThat(sizes.err()).contains("The minimum size (2097152 bytes) is larger");

        Run outside = run("search", "--in", home.toString());
        assertThat(outside.exitCode()).isEqualTo(1);
        assertThat(outside.err()).contains("is outside the search folders");

        Run badSize = run("search", "--min-size", "1XB");
        assertThat(badSize.exitCode()).isEqualTo(2);
        assertThat(badSize.err()).contains("The size \"1XB\" isn't understood");

        Run badDate = run("search", "--after", "yesterday");
        assertThat(badDate.exitCode()).isEqualTo(2);
        assertThat(badDate.err()).contains("The date \"yesterday\" isn't understood");
    }

    @Test
    void searchSuggestsLooseningTheFiltersWhenNothingMatches() {
        run("folders", "add", docs.toString());

        assertThat(run("search", "merge", "sort", "--type", "txt").out())
                .isEqualToIgnoringNewLines("No results. Try loosening the filters.");
        assertThat(run("search", "--type", "docx").out())
                .isEqualToIgnoringNewLines("No results. Try loosening the filters.");
    }

    @Test
    void parsesSizes() {
        assertThat(CliApp.parseSize("500")).isEqualTo(500);
        assertThat(CliApp.parseSize("10B")).isEqualTo(10);
        assertThat(CliApp.parseSize("1KB")).isEqualTo(1024);
        assertThat(CliApp.parseSize(" 1.5 mb ")).isEqualTo(1_572_864);
        assertThat(CliApp.parseSize("2GB")).isEqualTo(2L * 1024 * 1024 * 1024);
        assertThat(CliApp.parseSize("1tb")).isEqualTo(1L << 40);
        for (String bad : List.of("abc", "-1MB", "1XB", "MB", "")) {
            assertThatThrownBy(() -> CliApp.parseSize(bad))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("isn't understood");
        }
    }

    @Test
    void exclusionsAndErrorsAreReported() {
        run("folders", "add", docs.toString());
        Run exclude = run("exclude", "add", "*.bin");
        assertThat(exclude.exitCode()).isZero();
        assertThat(run("exclude", "list", "--built-in").out())
                .contains("Global: *.bin")
                .contains("Built-in")
                .contains(".ssh");
        assertThat(run("search", "photo").out()).contains("No results.");

        Run bad = run("exclude", "add", "*");
        assertThat(bad.exitCode()).isEqualTo(1);
        assertThat(bad.err()).contains("findany: ").contains("exclude everything");

        Run missing = run("folders", "add", home.resolve("nope").toString());
        assertThat(missing.exitCode()).isEqualTo(1);
        assertThat(missing.err()).contains("No such file or folder");

        Run covered = run("folders", "add", docs.toString());
        assertThat(covered.exitCode()).isEqualTo(1);
        assertThat(covered.err()).contains("already covered");

        Run gone = run("show", docs.resolve("missing.txt").toString());
        assertThat(gone.exitCode()).isEqualTo(1);
        assertThat(gone.err()).contains("no longer exists");

        Run rebuild = run("index", "rebuild");
        assertThat(rebuild.exitCode()).isZero();
        assertThat(rebuild.out()).contains("Index up to date: 3 files");
        assertThat(run("folders", "remove", docs.toString()).out()).contains("Removed");
        assertThat(run("search").out()).contains("The index is empty");
    }

    @Test
    void aCitedFileThatChangesWhileTheAgentAnswersIsMarkedChanged() throws Exception {
        Path dentist = docs.resolve("dentist.txt");
        String reply =
                "It is on March 4 [1].\n\nCITATIONS:\n[1] file: "
                        + dentist
                        + "\nquote: Dentist appointment on March 4, 2026.";
        // The user edits the file while the model is writing its answer.
        LlmClient editedMeanwhile =
                new LlmClient() {
                    @Override
                    public LlmResponse complete(LlmRequest request) throws LlmException {
                        if (request.messages().stream()
                                .noneMatch(m -> m.role() == Message.Role.TOOL)) {
                            return calls("search", Map.of("query", "dentist"));
                        }
                        try {
                            Files.writeString(
                                    dentist, "Dentist appointment moved to April 9, 2026.");
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                        return says(reply);
                    }

                    @Override
                    public boolean testConnection() {
                        return true;
                    }
                };
        service.close();
        service = service(home.resolve("app"), new ScriptedLlmClientFactory(editedMeanwhile));
        app = new CliApp(service);
        run("folders", "add", docs.toString());

        Run ask = run("ask", "When is my dentist appointment?");

        assertThat(ask.exitCode()).isZero();
        assertThat(ask.out())
                .contains(
                        "[1] [?] "
                                + dentist
                                + " (unverified: the file has changed since it was indexed)")
                .contains("1 of 1 citation could not be verified.");

        // The same in JSON, where a citation without a page has "page": null.
        Files.writeString(dentist, "Dentist appointment on March 4, 2026.");
        JsonNode json = new ObjectMapper().readTree(run("ask", "--json", "When?").out());
        JsonNode citation = json.get("citations").get(0);
        assertThat(citation.get("status").asText()).isEqualTo("source_changed");
        assertThat(citation.get("page").isNull()).isTrue();
    }

    @Test
    void foldersPauseResumeAndListShowEachFoldersState() throws Exception {
        Path other = home.resolve("other");
        Files.createDirectories(other);
        Files.writeString(other.resolve("plan.txt"), "A plan for the spring.");
        run("folders", "add", docs.toString());
        run("folders", "add", other.toString());
        assertThat(run("exclude", "add", "*.tmp", "--folder", docs.toString()).exitCode()).isZero();
        assertThat(run("policy", "local-only", other.toString()).exitCode()).isZero();

        Run pause = run("folders", "pause", docs.toString());
        assertThat(pause.exitCode()).isZero();
        // println ends lines with the system's line separator (\r\n on Windows).
        String newline = System.lineSeparator();
        assertThat(pause.out()).isEqualToNormalizingNewlines("Paused " + docs + "\n");
        assertThat(run("folders", "list").out())
                .contains(docs + "  (paused)  excludes: *.tmp" + newline)
                .contains(other + "  (local model only)" + newline);
        // A paused folder's files stay indexed but are left out of searches.
        assertThat(run("search", "merge", "sort").out()).doesNotContain("lecture.pdf");

        Run resume = run("folders", "resume", docs.toString());
        assertThat(resume.exitCode()).isZero();
        assertThat(resume.out()).isEqualToNormalizingNewlines("Resumed " + docs + "\n");
        assertThat(run("search", "merge", "sort").out()).contains("lecture.pdf");

        Run remove = run("exclude", "remove", "*.tmp", "--folder", docs.toString());
        assertThat(remove.exitCode()).isZero();
        assertThat(remove.out()).contains("No longer excluding *.tmp");
        assertThat(run("folders", "list").out())
                .contains(docs + newline)
                .doesNotContain("excludes:");

        // Errors name what was wrong.
        Run notSearched = run("folders", "pause", home.resolve("elsewhere").toString());
        assertThat(notSearched.exitCode()).isEqualTo(1);
        assertThat(notSearched.err()).contains("is not a search folder.");
        Run noRule = run("exclude", "remove", "*.log");
        assertThat(noRule.exitCode()).isEqualTo(1);
        assertThat(noRule.err()).contains("There is no exclusion \"*.log\".");

        // A search folder that is gone when the app starts is listed as unavailable.
        Files.delete(other.resolve("plan.txt"));
        Files.delete(other);
        restart();
        assertThat(run("folders", "list").out()).contains(other + "  (unavailable)");
    }

    @Test
    void anUnavailableFolderKeepsItsEntriesWhenTheExclusionsChange() throws Exception {
        Path drive = home.resolve("drive");
        Files.createDirectories(drive);
        Files.writeString(drive.resolve("plan.txt"), "A plan for the spring.");
        run("folders", "add", docs.toString());
        run("folders", "add", drive.toString());
        assertThat(run("index", "status").out()).contains("Files: 5 indexed");

        // The drive is unplugged, and the app is started again.
        Path unplugged = home.resolve("unplugged");
        Files.move(drive, unplugged);
        restart();
        assertThat(run("folders", "list").out()).contains(drive + "  (unavailable)");

        // Every way of changing the exclusions rescans folders; none may take the drive's
        // files for deleted ones. (Before the fix, the first one removed them.)
        assertThat(run("exclude", "add", "*.tmp").exitCode()).isZero();
        assertThat(run("exclude", "remove", "*.tmp").exitCode()).isZero();
        assertThat(run("exclude", "add", "*.log", "--folder", drive.toString()).exitCode())
                .isZero();
        assertThat(run("exclude", "remove", "*.log", "--folder", drive.toString()).exitCode())
                .isZero();
        assertThat(run("index", "status").out()).contains("Files: 5 indexed");

        // Plugged in again: the next start finds the drive and its files are still there.
        Files.move(unplugged, drive);
        restart();
        assertThat(run("folders", "list").out()).doesNotContain("(unavailable)");
        assertThat(run("search", "--keyword-only", "spring").out()).contains("plan.txt");
    }

    /** Closes the service and starts a new one on the same data folder, as a new process would. */
    void restart() throws Exception {
        service.close();
        service =
                service(
                        home.resolve("app"),
                        new ScriptedLlmClientFactory(
                                new ScriptedLlmClient(new LlmResponse("OK", List.of()))));
        app = new CliApp(service);
    }

    @Test
    void aSecondProcessSaysItIsReadOnlyAndRefusesChanges() throws Exception {
        run("folders", "add", docs.toString()); // this process now owns the index
        try (FindAnythingService second =
                service(
                        home.resolve("app"),
                        new ScriptedLlmClientFactory(
                                new ScriptedLlmClient(new LlmResponse("OK", List.of()))))) {
            CliApp secondApp = new CliApp(second);
            StringWriter out = new StringWriter();
            StringWriter err = new StringWriter();
            int code =
                    secondApp.run(
                            new String[] {"search", "merge", "sort"},
                            new PrintWriter(out, true),
                            new PrintWriter(err, true));

            assertThat(code).isZero();
            assertThat(err.toString())
                    .contains(
                            "Note: another Find Anything process is updating the index; this one"
                                    + " is read-only.");
            // It still searches the index the first process wrote.
            assertThat(out.toString()).contains("lecture.pdf");

            StringWriter refusal = new StringWriter();
            int pause =
                    secondApp.run(
                            new String[] {"folders", "pause", docs.toString()},
                            new PrintWriter(new StringWriter(), true),
                            new PrintWriter(refusal, true));
            assertThat(pause).isEqualTo(1);
            assertThat(refusal.toString())
                    .contains(
                            "Another Find Anything process is managing the index; this one is"
                                    + " read-only.");
        }
    }

    @Test
    void searchSaysWhenAFileIsPartlyIndexedOrHasNoText() throws Exception {
        // The scripted extractor truncates a file named "huge…"; an empty file has no text.
        Files.writeString(docs.resolve("huge-notes.txt"), "Notes on the spring budget.");
        Files.writeString(docs.resolve("blank-form.txt"), "");
        run("folders", "add", docs.toString());

        assertThat(run("search", "--keyword-only", "budget").out())
                .contains("huge-notes.txt")
                .contains(", modified ")
                .contains(" (partially indexed)");
        assertThat(run("search", "--keyword-only", "blank").out())
                .contains("blank-form.txt")
                .contains(" (no extractable text)");
    }

    @Test
    void foldersAddSaysWhenThePathIsAFileOrUnreadable() throws Exception {
        Run file = run("folders", "add", docs.resolve("dentist.txt").toString());
        assertThat(file.exitCode()).isEqualTo(1);
        assertThat(file.err()).contains("findany: Not a folder: " + docs.resolve("dentist.txt"));

        // Unreadable folders exist only where files have POSIX permissions (not on Windows).
        Path locked = home.resolve("locked");
        Files.createDirectories(locked);
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        Files.setPosixFilePermissions(locked, Set.of());
        try {
            assumeTrue(!Files.isReadable(locked), "running as root, which can read anything");
            Run unreadable = run("folders", "add", locked.toString());
            assertThat(unreadable.exitCode()).isEqualTo(1);
            assertThat(unreadable.err()).contains("findany: Can't read " + locked);
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void modelSetSavesNothingWhenTheBackendAnswersNothing() throws Exception {
        Path appData = home.resolve("silent");
        LlmClient silent =
                new LlmClient() {
                    @Override
                    public LlmResponse complete(LlmRequest request) {
                        return new LlmResponse("", List.of());
                    }

                    @Override
                    public boolean testConnection() {
                        return false; // reached, but the reply was empty
                    }
                };
        try (FindAnythingService silentService =
                service(appData, new ScriptedLlmClientFactory(silent))) {
            StringWriter out = new StringWriter();
            StringWriter err = new StringWriter();
            int code =
                    new CliApp(silentService)
                            .run(
                                    new String[] {"model", "set", "local"},
                                    new PrintWriter(out, true),
                                    new PrintWriter(err, true));

            assertThat(code).isEqualTo(CliApp.FAILURE);
            assertThat(out.toString())
                    .contains("The backend was reached but answered nothing.")
                    .doesNotContain("Saved");
            assertThat(err.toString()).contains("Nothing saved.");
            assertThat(appData.resolve("settings.json")).doesNotExist();
        }
    }

    @Test
    void aLongFileWithoutPagesIsPreviewedWholeAndInOrder() throws Exception {
        // Long enough for the test's Chunker(300) to split it into several passages, all on
        // "page" 0: the preview has to put them back together.
        StringBuilder text = new StringBuilder();
        for (int i = 1; i <= 12; i++) {
            text.append("Line ")
                    .append(i)
                    .append(" of the meeting notes about the budget review.\n");
        }
        text.append("Action item: book the room for Friday.");
        Path notes = docs.resolve("meeting-notes.txt");
        Files.writeString(notes, text);
        run("folders", "add", docs.toString());
        // The same Chunker(300) as service() splits the file into several passages.
        assertThat(
                        new Chunker(300)
                                .split(
                                        notes,
                                        new ExtractedDocument(
                                                "text/plain",
                                                List.of(text.toString()),
                                                false,
                                                false)))
                .hasSizeGreaterThan(1);

        Run show = run("show", notes.toString(), "--highlight", "Friday");

        assertThat(show.exitCode()).isZero();
        assertThat(show.out())
                .isEqualToNormalizingNewlines(
                        text.toString().replace("for Friday.", "for [[Friday]].") + "\n");
        assertThat(show.err()).contains("1 match for \"Friday\"");
    }

    @Test
    void aRedactionCategoryTurnedOffInTheSettingsIsOffWhenTheAppStarts() throws Exception {
        Path settingsFile = home.resolve("settings-sin-off.json");
        Files.writeString(
                settingsFile,
                "{\"privacy\": {\"disabledRedactionCategories\": [\""
                        + SinPattern.CATEGORY
                        + "\"]}}");

        // What the composition root (CliApp.createService) builds the redactor with.
        Redactor redactor = CliApp.loadRedactor(new SettingsStore(settingsFile, ENV));

        assertThat(redactor.isCategoryEnabled(SinPattern.CATEGORY)).isFalse();
        assertThat(redactor.isCategoryEnabled(CardNumberPattern.CATEGORY)).isTrue();
        RedactionResult result = redactor.redact("SIN 046 454 286, card 4111 1111 1111 1111.");
        assertThat(result.text()).contains("046 454 286").doesNotContain("4111 1111 1111 1111");
        assertThat(result.categories()).containsExactly(CardNumberPattern.CATEGORY);
    }

    @Test
    void aSettingsFileThatTurnsOffAnUnknownRedactionCategoryIsReported() throws Exception {
        Path settingsFile = home.resolve("bad-settings.json");
        Files.writeString(
                settingsFile, "{\"privacy\": {\"disabledRedactionCategories\": [\"horoscope\"]}}");
        SettingsStore store = new SettingsStore(settingsFile, ENV);

        assertThatThrownBy(() -> CliApp.loadRedactor(store))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("The settings file " + settingsFile)
                .hasMessageContaining("turns off a redaction category that doesn't exist");
    }

    @Test
    void resolvesTheDataFolderPerPlatform() {
        assertThat(CliApp.resolveHome(Map.of("FINDANY_HOME", "/tmp/x"), "Linux", "/home/u"))
                .isEqualTo(Path.of("/tmp/x").toAbsolutePath());
        assertThat(CliApp.resolveHome(Map.of(), "Linux", "/home/u"))
                .isEqualTo(Path.of("/home/u/.local/share/find-anything"));
        assertThat(CliApp.resolveHome(Map.of("XDG_DATA_HOME", "/data"), "Linux", "/home/u"))
                .isEqualTo(Path.of("/data/find-anything"));
        assertThat(
                        CliApp.resolveHome(
                                        Map.of("LOCALAPPDATA", "C:\\Users\\u\\AppData\\Local"),
                                        "Windows 11",
                                        "C:\\Users\\u")
                                .toString())
                .endsWith("FindAnything");
        assertThat(CliApp.resolveHome(Map.of(), "Mac OS X", "/Users/u"))
                .isEqualTo(Path.of("/Users/u/Library/Application Support/FindAnything"));
        assertThat(CliApp.formatSize(900)).isEqualTo("900 B");
        assertThat(CliApp.formatSize(90_000)).isEqualTo("88 KB");
        assertThat(CliApp.formatSize(3_000_000)).isEqualTo("2.9 MB");
    }

    @Test
    void modelSetTestsTheBackendThenSavesItWithoutTheKey() throws Exception {
        Run set = run("model", "set", "local", "--model", "tiny");
        assertThat(set.exitCode()).isZero();
        assertThat(set.out())
                .contains("Testing the local model tiny through Ollama at http://localhost:11434")
                .contains("Connection OK.")
                .contains("Saved. New conversations use the local model tiny");
        String saved = Files.readString(home.resolve("app/settings.json"));
        assertThat(saved).contains("\"LOCAL\"").contains("\"tiny\"").doesNotContain("sk-or");

        Run test = run("model", "test");
        assertThat(test.exitCode()).isZero();
        assertThat(test.out()).contains("local model tiny").contains("Connection OK.");

        Run cloud = run("model", "set", "CLOUD");
        assertThat(cloud.exitCode()).isZero();
        assertThat(cloud.out())
                .contains("cloud model vendor/model through OpenRouter")
                .contains("API key: set")
                .doesNotContain("sk-or");
        assertThat(Files.readString(home.resolve("app/settings.json")))
                .contains("\"CLOUD\"")
                .doesNotContain("sk-or");
        assertThat(run("model", "set", "cloud", "--model", "vendor/other").out())
                .contains("Saved. New conversations use the cloud model vendor/other");
        assertThat(run("model", "test").out()).contains("vendor/other");
    }

    @Test
    void modelSetReportsAFailedTestAndSavesNothing() throws Exception {
        Path appData = home.resolve("failing");
        try (FindAnythingService failing =
                service(
                        appData,
                        new ScriptedLlmClientFactory(
                                new ScriptedLlmClient(
                                        new LlmException(
                                                "Can't reach Ollama at http://localhost:11434."))))) {
            Run run = new Run(0, "", "");
            StringWriter out = new StringWriter();
            StringWriter err = new StringWriter();
            int code =
                    new CliApp(failing)
                            .run(
                                    new String[] {"model", "set", "local"},
                                    new PrintWriter(out, true),
                                    new PrintWriter(err, true));
            run = new Run(code, out.toString(), err.toString());
            assertThat(run.exitCode()).isEqualTo(CliApp.FAILURE);
            assertThat(run.err())
                    .contains("findany: Can't reach Ollama at http://localhost:11434.");
            assertThat(run.out()).doesNotContain("Saved");
            assertThat(appData.resolve("settings.json")).doesNotExist();
        }
    }

    @Test
    void modelAloneAndABadBackendPrintUsage() {
        assertThat(run("model").out())
                .contains("Usage: findany model")
                .contains("set")
                .contains("test");
        Run bad = run("model", "set", "remote");
        assertThat(bad.exitCode()).isEqualTo(2);
        assertThat(bad.err()).contains("cloud").contains("local");
    }

    // ------------------------------------------------------------------ privacy (F13, F14)

    static final String BANK_DETAILS =
            "FAKE TEST DATA, NOT REAL\nCard number: 4111 1111 1111 1111\nSIN: 046 454 286\n"
                    + "API key: sk-test-FAKE-1234567890abcdef\n";

    /** A model that reads the bank details and answers, for this many requests. */
    static ScriptedLlmClient readsTheBankDetails(Path bank, int requests) {
        LlmResponse read = calls("read_excerpt", Map.of("file", bank.toString()));
        LlmResponse answer = says("Your bank details are in one file.");
        LlmResponse[] script = new LlmResponse[2 * requests];
        for (int i = 0; i < requests; i++) {
            script[2 * i] = read;
            script[2 * i + 1] = answer;
        }
        return new ScriptedLlmClient(script);
    }

    /** The text of the newest log entry's last message: the tool result the model was sent. */
    String latestLoggedToolText() throws Exception {
        var excerpts = service.getPrivacyLog(1).get(0).excerpts();
        return excerpts.get(excerpts.size() - 1).text();
    }

    @Test
    void privacyCommandsShowRedactWithholdAndLogWhatCloudModelsGet() throws Exception {
        Path privateFolder = docs.resolve("private");
        Files.createDirectories(privateFolder);
        Path bank = privateFolder.resolve("bank-details.txt");
        Files.writeString(bank, BANK_DETAILS);
        useModel(readsTheBankDetails(bank, 3));
        run("folders", "add", docs.toString());

        Run status = run("privacy");
        assertThat(status.exitCode()).isZero();
        assertThat(status.out())
                .contains("card-number  on")
                .contains("sin          on")
                .contains(CliApp.Privacy.LIMITATION)
                .contains("No folder is marked local model only")
                .contains("Privacy log: " + service.getPrivacyLogFile());
        assertThat(run("privacy-log").out())
                .startsWith("Nothing has been sent to a cloud model.")
                .contains("Full text: " + service.getPrivacyLogFile());

        // A cloud request: the excerpt goes out redacted, and the log shows it that way.
        assertThat(run("ask", "What are my bank details?").exitCode()).isZero();
        Run log = run("privacy-log", "--last", "1");
        assertThat(log.exitCode()).isZero();
        assertThat(log.out())
                .startsWith("1. ")
                .contains("vendor/model")
                .contains("Redacted: card-number, sin, api-key")
                .contains("[tool] (bank-details.txt) ")
                .contains("[user] What are my bank details?")
                .doesNotContain("4111")
                .doesNotContain("046 454 286")
                .doesNotContain("sk-test");
        // The printed excerpt is cut at 200 characters, and the path takes a share of them that
        // differs by platform, so the text itself is checked in the log.
        assertThat(latestLoggedToolText())
                .contains("Card number: [redacted: card-number]")
                .contains("SIN: [redacted: sin]")
                .contains("API key: [redacted: api-key]");
        assertThat(run("privacy-log", "--last", "0").exitCode()).isEqualTo(2);

        // Marked local-only, the file's text is withheld and the answer says so.
        Run mark = run("policy", "local-only", privateFolder.toString());
        assertThat(mark.exitCode()).isZero();
        assertThat(mark.out()).startsWith("Marked " + privateFolder + " local model only");
        assertThat(run("folders", "list").out()).contains("(local model only: private)");
        assertThat(run("privacy").out()).contains("  " + privateFolder);
        Run withheld = run("ask", "What are my bank details?");
        assertThat(withheld.exitCode()).isZero();
        assertThat(withheld.out()).contains("Note: " + FindAnythingService.SOURCES_WITHHELD);
        assertThat(run("privacy-log", "--last", "1").out())
                .contains("Withheld: bank-details.txt")
                .contains("[withheld: local-only source]")
                .doesNotContain("FAKE TEST DATA");

        // Unmarked again, with one category turned off.
        assertThat(run("policy", "local-only", privateFolder.toString(), "--off").out())
                .startsWith("Removed the local-only mark from " + privateFolder);
        Run disable = run("privacy", "redact", "--disable", "sin");
        assertThat(disable.exitCode()).isZero();
        assertThat(disable.out()).startsWith("Redaction of sin is off");
        assertThat(run("privacy").out()).contains("sin          off");
        run("ask", "What are my bank details?");
        assertThat(run("privacy-log", "--last", "1").out())
                .contains("Redacted: card-number, api-key")
                .doesNotContain("4111");
        assertThat(latestLoggedToolText())
                .contains("SIN: 046 454 286")
                .contains("Card number: [redacted: card-number]");
        assertThat(run("privacy", "redact", "--enable", "sin").out())
                .startsWith("Redaction of sin is on");
        assertThat(Files.readString(home.resolve("app/settings.json")))
                .contains("\"privacy\"")
                .doesNotContain("sin");

        // The errors: an unknown category, a folder outside the search folders, missing options.
        Run unknown = run("privacy", "redact", "--disable", "email");
        assertThat(unknown.exitCode()).isEqualTo(1);
        assertThat(unknown.err()).contains("There is no redaction category \"email\"");
        Run outside = run("policy", "local-only", home.resolve("elsewhere").toString());
        assertThat(outside.exitCode()).isEqualTo(1);
        assertThat(outside.err()).contains("is not in a search folder");
        assertThat(run("privacy", "redact").exitCode()).isEqualTo(2);
        assertThat(run("privacy", "redact", "--enable", "sin", "--disable", "sin").exitCode())
                .isEqualTo(2);
    }
}
