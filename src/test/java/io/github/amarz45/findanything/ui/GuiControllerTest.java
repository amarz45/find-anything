package io.github.amarz45.findanything.ui;

import static io.github.amarz45.findanything.ui.FxTestSupport.awaitFx;
import static io.github.amarz45.findanything.ui.FxTestSupport.onFxThread;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.amarz45.findanything.config.BackendType;
import io.github.amarz45.findanything.core.FindAnythingService;
import io.github.amarz45.findanything.llm.LlmClient;
import io.github.amarz45.findanything.llm.LlmException;
import io.github.amarz45.findanything.llm.LlmRequest;
import io.github.amarz45.findanything.llm.LlmResponse;
import io.github.amarz45.findanything.llm.Message;
import io.github.amarz45.findanything.llm.ScriptedLlmClient;
import io.github.amarz45.findanything.llm.ScriptedLlmClientFactory;
import io.github.amarz45.findanything.storage.IndexMode;
import io.github.amarz45.findanything.storage.SearchFilters;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import javafx.event.ActionEvent;
import javafx.event.Event;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.CheckMenuItem;
import javafx.scene.control.ChoiceBox;
import javafx.scene.control.DatePicker;
import javafx.scene.control.DialogEvent;
import javafx.scene.control.DialogPane;
import javafx.scene.control.Hyperlink;
import javafx.scene.control.Label;
import javafx.scene.control.MenuButton;
import javafx.scene.control.MenuItem;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleButton;
import javafx.scene.layout.VBox;
import javafx.scene.text.Text;
import javafx.stage.Stage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Drives the real views through the controller, with the real facade on a scratch home. */
class GuiControllerTest {

    @TempDir Path home;
    Path docs;
    FindAnythingService service;
    MainWindow window;
    GuiController controller;
    Stage stage;

    @BeforeEach
    void setUp() throws Exception {
        docs = home.resolve("docs");
        Files.createDirectories(docs);
        Files.writeString(docs.resolve("dentist.txt"), "Dentist appointment on March 4, 2026.");
        Files.writeString(
                docs.resolve("lecture.pdf"), "Slide one.\fMerge sort runs in O(n log n) time.");
        Files.writeString(docs.resolve("photo.bin"), "binary");
        Files.writeString(docs.resolve("corrupt.txt"), "bad");
        service = newService();
        assertThat(service.open(false)).isEqualTo(IndexMode.WRITER);
        onFxThread(
                () -> {
                    window = new MainWindow();
                    controller = new GuiController(service, window);
                    stage = new Stage();
                    window.show(stage);
                });
    }

    @AfterEach
    void tearDown() throws Exception {
        onFxThread(() -> stage.hide());
        service.close();
    }

    @Test
    void aModelThatCannotBeLoadedIsReportedOnceAndSearchGoesOnByKeywords() throws Exception {
        io.github.amarz45.findanything.embedding.ScriptedEmbeddingModel broken =
                new io.github.amarz45.findanything.embedding.ScriptedEmbeddingModel();
        broken.failWith("The embedding model could not be loaded: no native library");
        onFxThread(() -> stage.hide());
        service.close();
        service =
                CliAppTest.service(
                        home.resolve("broken"),
                        new ScriptedLlmClientFactory(
                                new ScriptedLlmClient(new LlmResponse("OK", List.of()))),
                        broken);
        assertThat(service.open(false)).isEqualTo(IndexMode.WRITER);
        onFxThread(
                () -> {
                    window = new MainWindow();
                    controller = new GuiController(service, window);
                    stage = new Stage();
                    window.show(stage);
                });

        // The model is loaded at startup, in the background; its failure is shown in the bar.
        awaitFx(
                () -> GuiController.SEMANTIC_SEARCH_UNAVAILABLE.equals(errorNow(window)),
                () -> "the warning, shown " + errorNow(window));

        onFxThread(() -> controller.onAddFolder(docs));
        awaitFiles("dentist.txt", "lecture.pdf", "photo.bin", "corrupt.txt");
        onFxThread(() -> input().setText("merge"));
        awaitFiles("lecture.pdf");
        // The index is up to date, and the status says what search by meaning lacks.
        awaitFx(
                () -> statusNow(window).startsWith("Up to date"),
                () -> "status " + statusNow(window));
        assertThat(status(window)).contains("3 passages not embedded");
    }

    FindAnythingService newService() throws Exception {
        return CliAppTest.service(
                home.resolve("app"),
                new ScriptedLlmClientFactory(
                        new ScriptedLlmClient(new LlmResponse("OK", List.of()))));
    }

    /** Replaces the service and the window with ones whose model comes from this factory. */
    void useModel(ScriptedLlmClientFactory factory) throws Exception {
        onFxThread(() -> stage.hide());
        service.close();
        service = CliAppTest.service(home.resolve("app"), factory);
        assertThat(service.open(false)).isEqualTo(IndexMode.WRITER);
        onFxThread(
                () -> {
                    window = new MainWindow();
                    controller = new GuiController(service, window);
                    stage = new Stage();
                    window.show(stage);
                });
    }

    /** The texts of the detail pane's nodes matching the selector. */
    List<String> detailTexts(String selector) throws Exception {
        return onFxThread(
                () -> {
                    window.applyCss();
                    window.layout();
                    return window.getDetailPane().lookupAll(selector).stream()
                            .map(DetailPaneTest::textOf)
                            .filter(text -> text != null)
                            .toList();
                });
    }

    void awaitDetail(String selector) throws Exception {
        awaitFx(
                () -> window.getDetailPane().lookup(selector) != null,
                () -> "a node matching " + selector + " in the detail pane");
    }

    static ScriptedLlmClient mergeSortScript(Path lecture, Path dentist) {
        return new ScriptedLlmClient(
                CliAppTest.calls("search", Map.of("query", "merge sort")),
                CliAppTest.says(
                        "Merge sort runs in O(n log n) time [1]. Your dentist appointment is on"
                                + " March 11 [2].\n\nCITATIONS:\n[1] file: "
                                + lecture
                                + "\npage: 2\nquote: Merge sort runs in O(n log n) time.\n"
                                + "[2] file: "
                                + dentist
                                + "\nquote: Dentist appointment on March 11, 2026."));
    }

    // ------------------------------------------------------------------ helpers

    Set<String> shownFiles(MainWindow window) throws Exception {
        return onFxThread(
                () ->
                        window.getResultsView().getItems().stream()
                                .map(result -> result.file().path().getFileName().toString())
                                .collect(Collectors.toSet()));
    }

    void awaitFiles(String... names) throws Exception {
        Set<String> expected = Set.of(names);
        awaitFx(
                () -> {
                    try {
                        return shownFilesNow(window).equals(expected);
                    } catch (RuntimeException e) {
                        return false;
                    }
                },
                () -> "results " + expected + ", shown " + shownFilesNow(window));
    }

    private static Set<String> shownFilesNow(MainWindow window) {
        return window.getResultsView().getItems().stream()
                .map(result -> result.file().path().getFileName().toString())
                .collect(Collectors.toSet());
    }

    String status(MainWindow window) throws Exception {
        return onFxThread(() -> statusNow(window));
    }

    /** For conditions that already run on the JavaFX thread, and for failure messages. */
    private static String statusNow(MainWindow window) {
        return ((Label) window.lookup(".status-bar")).getText();
    }

    List<String> chips(MainWindow window) throws Exception {
        return onFxThread(
                () ->
                        window.lookupAll(".chip").stream()
                                .map(node -> ((MenuButton) node).getText())
                                .toList());
    }

    String error(MainWindow window) throws Exception {
        return onFxThread(
                () -> {
                    Node bar = window.lookup(".error-bar");
                    return bar.isVisible() ? ((Label) bar.lookup(".label")).getText() : null;
                });
    }

    TextField input() {
        return (TextField) window.lookup(".query-input");
    }

    @Test
    void listsEveryFileThenFiltersAsTheUserTypes() throws Exception {
        onFxThread(() -> controller.onAddFolder(docs));
        assertThat(chips(window)).containsExactly("docs");
        awaitFiles("dentist.txt", "lecture.pdf", "photo.bin", "corrupt.txt");
        awaitFx(
                () -> statusNow(window).startsWith("Up to date"),
                () -> "status " + statusNow(window));
        assertThat(status(window)).isEqualTo("Up to date · 1 file could not be read");

        onFxThread(() -> input().setText("merge"));
        awaitFiles("lecture.pdf");
        onFxThread(() -> input().setText("nothing-like-this"));
        awaitFiles();
        onFxThread(() -> input().clear());
        awaitFiles("dentist.txt", "lecture.pdf", "photo.bin", "corrupt.txt");
    }

    // ------------------------------------------------------------------ filters (F04)

    /** For conditions on the JavaFX thread: the error bar's message, or null when it is hidden. */
    private static String errorNow(MainWindow window) {
        Node bar = window.lookup(".error-bar");
        return bar.isVisible() ? ((Label) bar.lookup(".label")).getText() : null;
    }

    ToggleButton filtersToggle() {
        return (ToggleButton) window.lookup(".filters-toggle");
    }

    CheckMenuItem typeItem(String type) {
        return ((MenuButton) window.lookup(".type-filter"))
                .getItems().stream()
                        .filter(item -> item.getText().equals(type))
                        .map(CheckMenuItem.class::cast)
                        .findFirst()
                        .orElseThrow();
    }

    /** Types into a size field and presses Enter. */
    void enterSize(String selector, String text) {
        TextField field = (TextField) window.lookup(selector);
        field.setText(text);
        field.getOnAction().handle(new ActionEvent());
    }

    String noResultsText() throws Exception {
        return onFxThread(
                () -> {
                    VBox placeholder = (VBox) window.getResultsView().getPlaceholder();
                    return ((Label) placeholder.getChildren().get(0)).getText();
                });
    }

    @Test
    void filtersNarrowTheResultsAndClearingThemBringsEveryFileBack() throws Exception {
        Path school = Files.createDirectories(docs.resolve("school"));
        Files.writeString(school.resolve("essay.txt"), "An essay on merge sort. ".repeat(100));
        Files.setLastModifiedTime(
                docs.resolve("dentist.txt"),
                FileTime.from(
                        LocalDate.of(2024, 6, 15)
                                .atTime(12, 0)
                                .atZone(ZoneId.systemDefault())
                                .toInstant()));
        String[] everyFile = {
            "dentist.txt", "lecture.pdf", "photo.bin", "corrupt.txt", "essay.txt"
        };
        onFxThread(() -> controller.onAddFolder(docs));
        awaitFiles(everyFile);

        // The row opens from the button beside the chips.
        Node row = window.lookup(".filter-row");
        assertThat(onFxThread(row::isVisible)).isFalse();
        onFxThread(() -> filtersToggle().fire());
        assertThat(onFxThread(row::isVisible)).isTrue();

        onFxThread(() -> typeItem("pdf").setSelected(true));
        awaitFiles("lecture.pdf");
        assertThat(onFxThread(() -> filtersToggle().getText())).isEqualTo("Filters (1)");
        assertThat(onFxThread(() -> ((MenuButton) window.lookup(".type-filter")).getText()))
                .isEqualTo("pdf");

        // The filters apply to a typed query too, and an empty table suggests loosening them.
        onFxThread(() -> input().setText("dentist"));
        awaitFiles();
        awaitFx(
                () ->
                        ResultsView.NO_RESULTS_WITH_FILTERS.equals(
                                ((Label) window.getResultsView().getPlaceholder().lookup(".label"))
                                        .getText()),
                () -> "the suggestion to loosen the filters");
        onFxThread(() -> input().clear());
        awaitFiles("lecture.pdf");

        onFxThread(() -> ((Button) window.lookup(".clear-filters")).fire());
        awaitFiles(everyFile);
        assertThat(onFxThread(() -> filtersToggle().getText())).isEqualTo("Filters");
        assertThat(noResultsText()).isEqualTo(ResultsView.NO_RESULTS);

        onFxThread(
                () ->
                        ((DatePicker) window.lookup(".modified-to"))
                                .setValue(LocalDate.of(2024, 12, 31)));
        awaitFiles("dentist.txt");
        onFxThread(() -> ((Button) window.lookup(".clear-filters")).fire());
        awaitFiles(everyFile);

        onFxThread(() -> enterSize(".min-size", "1KB"));
        awaitFiles("essay.txt");
        onFxThread(() -> enterSize(".min-size", ""));
        onFxThread(() -> enterSize(".max-size", "10"));
        awaitFiles("photo.bin", "corrupt.txt");
        onFxThread(() -> ((Button) window.lookup(".clear-filters")).fire());
        awaitFiles(everyFile);

        // The location menu lists the search folders; a folder inside one is chosen with a dialog,
        // so that filter is set the way the window reports it.
        MenuButton location = (MenuButton) window.lookup(".location-filter");
        assertThat(onFxThread(() -> location.getItems().stream().map(MenuItem::getText).toList()))
                .containsExactly(MainWindow.ANYWHERE, docs.toString(), "Choose a folder…");
        onFxThread(
                () ->
                        controller.onFiltersChanged(
                                new SearchFilters(Set.of(), null, null, -1, -1, school)));
        awaitFiles("essay.txt");
        onFxThread(() -> controller.onFiltersChanged(SearchFilters.NONE));
        awaitFiles(everyFile);

        // Ask mode has no filters: the agent sets its own.
        onFxThread(() -> window.setMode(SearchMode.ASK));
        assertThat(onFxThread(row::isVisible)).isFalse();
        assertThat(onFxThread(() -> filtersToggle().isVisible())).isFalse();
        onFxThread(() -> window.setMode(SearchMode.SEARCH));
        assertThat(onFxThread(row::isVisible)).isTrue();
    }

    @Test
    void choosingASearchFolderInTheLocationMenuFiltersByItUntilItIsRemoved() throws Exception {
        Path other = home.resolve("other");
        Files.createDirectories(other);
        Files.writeString(other.resolve("plan.txt"), "A plan for the spring.");
        onFxThread(() -> controller.onAddFolder(docs));
        onFxThread(() -> controller.onAddFolder(other));
        awaitFiles("dentist.txt", "lecture.pdf", "photo.bin", "corrupt.txt", "plan.txt");

        MenuButton location = (MenuButton) window.lookup(".location-filter");
        onFxThread(
                () ->
                        location.getItems().stream()
                                .filter(item -> item.getText().equals(other.toString()))
                                .findFirst()
                                .orElseThrow()
                                .fire());
        awaitFiles("plan.txt");
        assertThat(onFxThread(location::getText)).isEqualTo("other");
        assertThat(onFxThread(() -> location.getTooltip().getText())).isEqualTo(other.toString());

        // A location whose search folder is removed would filter everything out: it is reset.
        onFxThread(() -> controller.onRemoveFolder(other));
        awaitFiles("dentist.txt", "lecture.pdf", "photo.bin", "corrupt.txt");
        assertThat(onFxThread(location::getText)).isEqualTo(MainWindow.ANYWHERE);
        assertThat(onFxThread(location::getTooltip)).isNull();
    }

    @Test
    void filtersThatMakeNoSenseShowAMessageThatGoesAwayWhenFixed() throws Exception {
        onFxThread(() -> controller.onAddFolder(docs));
        awaitFiles("dentist.txt", "lecture.pdf", "photo.bin", "corrupt.txt");
        DatePicker from = (DatePicker) window.lookup(".modified-from");
        DatePicker to = (DatePicker) window.lookup(".modified-to");

        onFxThread(() -> from.setValue(LocalDate.of(2026, 12, 1)));
        onFxThread(() -> to.setValue(LocalDate.of(2026, 1, 1)));
        awaitFx(
                () -> String.valueOf(errorNow(window)).startsWith("The start date (2026-12-01)"),
                () -> "the start date message, shown " + errorNow(window));
        onFxThread(() -> to.setValue(null));
        onFxThread(() -> from.setValue(null));
        awaitFiles("dentist.txt", "lecture.pdf", "photo.bin", "corrupt.txt");
        assertThat(error(window)).isNull();

        // A size that can't be read is reported at once, and no search runs with it.
        onFxThread(() -> enterSize(".min-size", "1XB"));
        assertThat(error(window)).contains("The size \"1XB\" isn't understood");
        assertThat(shownFiles(window)).hasSize(4);
        onFxThread(() -> enterSize(".min-size", "40"));
        assertThat(error(window)).isNull();
        awaitFiles("lecture.pdf");

        // A location outside the search folders is rejected.
        onFxThread(
                () ->
                        controller.onFiltersChanged(
                                new SearchFilters(Set.of(), null, null, -1, -1, home)));
        awaitFx(
                () -> String.valueOf(errorNow(window)).contains("is outside the search folders"),
                () -> "the location message, shown " + errorNow(window));

        // Other errors stay until they are dismissed.
        onFxThread(() -> controller.onAddFolder(home.resolve("missing")));
        onFxThread(() -> controller.onFiltersChanged(SearchFilters.NONE));
        awaitFiles("dentist.txt", "lecture.pdf", "photo.bin", "corrupt.txt");
        assertThat(error(window)).startsWith("No such file or folder");
    }

    @Test
    void selectingAResultShowsItsPreviewWithTheQueryHighlighted() throws Exception {
        onFxThread(() -> controller.onAddFolder(docs));
        awaitFiles("dentist.txt", "lecture.pdf", "photo.bin", "corrupt.txt");
        onFxThread(() -> input().setText("merge sort"));
        awaitFiles("lecture.pdf");

        onFxThread(() -> window.getResultsView().getSelectionModel().select(0));
        awaitFx(
                () -> {
                    Node header = window.getDetailPane().lookup(".detail-header");
                    return header != null && "lecture.pdf".equals(((Label) header).getText());
                },
                () -> "the preview of lecture.pdf");
        List<String> highlights =
                onFxThread(
                        () ->
                                window.getDetailPane().lookupAll(".highlight").stream()
                                        .map(node -> ((Text) node).getText())
                                        .toList());
        assertThat(highlights).containsExactly("Merge sort");
    }

    @Test
    void theSelectedFilesPreviewIsLoadedAgainWhenTheFileIsIndexedAgain() throws Exception {
        onFxThread(() -> controller.onAddFolder(docs));
        awaitFiles("dentist.txt", "lecture.pdf", "photo.bin", "corrupt.txt");
        onFxThread(() -> input().setText("merge"));
        awaitFiles("lecture.pdf");
        onFxThread(() -> window.getResultsView().getSelectionModel().select(0));
        awaitFx(
                () -> window.getDetailPane().lookupAll(".highlight").size() == 1,
                () -> "the preview of lecture.pdf with one match");

        Files.writeString(
                docs.resolve("lecture.pdf"), "Slide one.\fTo merge two runs, merge them in order.");
        // Any new rule makes the folders be rescanned, which finds the edit as the watcher would.
        service.addExclusion("*.nothing", null);
        awaitFx(
                () -> window.getDetailPane().lookupAll(".highlight").size() == 2,
                () -> "the preview of the edited lecture.pdf with two matches");
        assertThat(onFxThread(() -> window.getResultsView().getSelectedResults())).hasSize(1);
    }

    @Test
    void selectingAFileDeletedSinceItWasIndexedSaysItNoLongerExists() throws Exception {
        onFxThread(() -> controller.onAddFolder(docs));
        awaitFiles("dentist.txt", "lecture.pdf", "photo.bin", "corrupt.txt");
        onFxThread(() -> input().setText("dentist"));
        awaitFiles("dentist.txt");

        // Deleted after the search listed it, before any rescan noticed.
        Files.delete(docs.resolve("dentist.txt"));
        onFxThread(() -> window.getResultsView().getSelectionModel().select(0));

        awaitFx(
                () -> GuiController.FILE_GONE.equals(errorNow(window)),
                () -> "the \"no longer exists\" message, shown " + errorNow(window));
        assertThat(onFxThread(() -> window.getDetailPane().lookupAll(".highlight"))).isEmpty();
    }

    @Test
    void thePreviewIsEmptiedWhenTheSelectedFileLeavesTheResults() throws Exception {
        onFxThread(() -> controller.onAddFolder(docs));
        awaitFiles("dentist.txt", "lecture.pdf", "photo.bin", "corrupt.txt");
        onFxThread(() -> input().setText("merge"));
        awaitFiles("lecture.pdf");
        onFxThread(() -> window.getResultsView().getSelectionModel().select(0));
        awaitFx(
                () -> window.getDetailPane().lookupAll(".highlight").size() == 1,
                () -> "the preview of lecture.pdf with one match");

        // Deleted: the rescan removes it from the index, the table and the preview.
        Files.delete(docs.resolve("lecture.pdf"));
        service.addExclusion("*.nothing", null);
        awaitFx(
                () -> window.getDetailPane().lookupAll(".highlight").isEmpty(),
                () -> "the preview emptied after lecture.pdf was deleted");
        assertThat(previewMessage()).isEqualTo(DetailPane.SELECT_A_RESULT);
        assertThat(error(window)).isNull();

        // A new query that doesn't match the selected file empties its preview too.
        onFxThread(() -> input().setText("dentist"));
        awaitFiles("dentist.txt");
        onFxThread(() -> window.getResultsView().getSelectionModel().select(0));
        awaitFx(
                () -> window.getDetailPane().lookupAll(".highlight").size() == 1,
                () -> "the preview of dentist.txt with one match");
        onFxThread(() -> input().setText("photo"));
        awaitFiles("photo.bin");
        awaitFx(
                () -> window.getDetailPane().lookupAll(".highlight").isEmpty(),
                () -> "the preview emptied after dentist.txt left the results");
        assertThat(previewMessage()).isEqualTo(DetailPane.SELECT_A_RESULT);
    }

    String previewMessage() throws Exception {
        return onFxThread(
                () -> ((Label) window.getDetailPane().lookup(".preview-message")).getText());
    }

    @Test
    void folderProblemsAppearInTheErrorBar() throws Exception {
        onFxThread(() -> controller.onAddFolder(docs));
        Path inside = docs.resolve("inside");
        Files.createDirectories(inside);
        onFxThread(() -> controller.onAddFolder(inside));
        assertThat(error(window)).isNotBlank();
        assertThat(chips(window)).containsExactly("docs");

        onFxThread(() -> controller.onAddFolder(home.resolve("missing")));
        assertThat(error(window)).startsWith("No such file or folder");

        onFxThread(() -> ((javafx.scene.control.Button) window.lookup(".dismiss-error")).fire());
        assertThat(error(window)).isNull();
    }

    @Test
    void removingAFolderClearsItsChipAndItsResults() throws Exception {
        onFxThread(() -> controller.onAddFolder(docs));
        awaitFiles("dentist.txt", "lecture.pdf", "photo.bin", "corrupt.txt");

        onFxThread(() -> controller.onRemoveFolder(docs));
        assertThat(chips(window)).isEmpty();
        awaitFiles();
        assertThat(error(window)).isNull();
    }

    @Test
    void aReadOnlyProcessShowsItsStatusAndRefusesFolderChanges() throws Exception {
        onFxThread(() -> controller.onAddFolder(docs));
        awaitFiles("dentist.txt", "lecture.pdf", "photo.bin", "corrupt.txt");

        FindAnythingService second = newService();
        try {
            assertThat(second.open(false)).isEqualTo(IndexMode.READ_ONLY);
            MainWindow[] other = new MainWindow[1];
            GuiController[] otherController = new GuiController[1];
            Stage[] otherStage = new Stage[1];
            onFxThread(
                    () -> {
                        other[0] = new MainWindow();
                        otherController[0] = new GuiController(second, other[0]);
                        otherStage[0] = new Stage();
                        other[0].show(otherStage[0]);
                    });
            try {
                awaitFx(
                        () -> statusNow(other[0]).startsWith(MainWindow.READ_ONLY_STATUS),
                        () -> "read-only status, got " + statusNow(other[0]));
                assertThat(chips(other[0])).containsExactly("docs");
                assertThat(onFxThread(() -> other[0].lookup(".add-folder").isDisable())).isTrue();
                awaitFx(
                        () -> shownFilesNow(other[0]).size() == 4,
                        () -> "the read-only process lists the files");

                Path more = home.resolve("more");
                Files.createDirectories(more);
                onFxThread(() -> otherController[0].onAddFolder(more));
                assertThat(error(other[0])).contains("read-only");
                assertThat(chips(other[0])).containsExactly("docs");
            } finally {
                onFxThread(() -> otherStage[0].hide());
            }
        } finally {
            second.close();
        }
    }

    @Test
    void askShowsTheAnswerWithItsCitationsAndOpensACitedFile() throws Exception {
        Path lecture = docs.resolve("lecture.pdf");
        Path dentist = docs.resolve("dentist.txt");
        useModel(new ScriptedLlmClientFactory(mergeSortScript(lecture, dentist)));
        onFxThread(() -> controller.onAddFolder(docs));
        awaitFiles("dentist.txt", "lecture.pdf", "photo.bin", "corrupt.txt");

        onFxThread(() -> controller.onAskSubmitted("How fast is merge sort?"));
        awaitDetail(".answer");
        assertThat(window.getMode()).isEqualTo(SearchMode.ASK);
        assertThat(detailTexts(".request")).containsExactly("How fast is merge sort?");
        assertThat(detailTexts(".progress")).isEmpty();
        assertThat(detailTexts(".citation-verified")).containsExactly("[1 ✓]");
        assertThat(detailTexts(".citation-unverified")).containsExactly("[2 ?]");
        assertThat(detailTexts(".source .hyperlink"))
                .containsExactly("[1] lecture.pdf, page 2", "[2] dentist.txt");
        assertThat(shownFiles(window)).contains("lecture.pdf");
        assertThat(onFxThread(() -> input().isDisable())).isFalse();

        // A citation opens the preview at the quote; Back returns to the conversation.
        onFxThread(() -> ((Hyperlink) window.getDetailPane().lookup(".citation-verified")).fire());
        awaitFx(
                () -> {
                    Node header = window.getDetailPane().lookup(".detail-header");
                    return header != null && "lecture.pdf".equals(((Label) header).getText());
                },
                () -> "the preview of lecture.pdf");
        assertThat(detailTexts(".highlight"))
                .containsExactly("Merge sort runs in O(n log n) time.");
        onFxThread(() -> ((Button) window.getDetailPane().lookup(".back-button")).fire());
        assertThat(onFxThread(() -> window.getDetailPane().lookup(".request").isVisible()))
                .isTrue();

        // New conversation empties the pane and the table.
        onFxThread(() -> controller.onNewConversation());
        assertThat(detailTexts(".request")).isEmpty();
        assertThat(detailTexts(".answer")).isEmpty();
        assertThat(detailTexts(".conversation-empty")).containsExactly(DetailPane.ASK_A_QUESTION);
        assertThat(shownFiles(window)).isEmpty();
    }

    @Test
    void aRequestTypedAndSentWithEnterThatFailsSaysSoAndFreesTheInput() throws Exception {
        // A failure that isn't the model being unavailable (which falls back to instant search):
        // a client with nothing to reply throws, as a bug would.
        useModel(new ScriptedLlmClientFactory(new ScriptedLlmClient()));
        onFxThread(() -> controller.onAddFolder(docs));
        awaitFiles("dentist.txt", "lecture.pdf", "photo.bin", "corrupt.txt");

        onFxThread(() -> window.setMode(SearchMode.ASK));
        onFxThread(() -> input().setText("How fast is merge sort?"));
        onFxThread(() -> input().fireEvent(new ActionEvent())); // the Enter key
        awaitDetail(".answer");

        assertThat(detailTexts(".request")).containsExactly("How fast is merge sort?");
        assertThat(String.join("", detailTexts(".answer Text")))
                .isEqualTo(GuiController.REQUEST_FAILED);
        assertThat(detailTexts(".notice"))
                .singleElement()
                .asString()
                .contains("No scripted response left.");
        assertThat(onFxThread(() -> input().getText())).isEmpty();
        assertThat(onFxThread(() -> input().isDisable())).isFalse();

        // Enter with nothing typed sends nothing.
        onFxThread(() -> input().fireEvent(new ActionEvent()));
        assertThat(detailTexts(".request")).hasSize(1);
    }

    @Test
    void anAnswerThatArrivesAfterANewConversationStartedIsNotShownInIt() throws Exception {
        CountDownLatch asked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        LlmClient slow =
                new LlmClient() {
                    @Override
                    public LlmResponse complete(LlmRequest request) throws LlmException {
                        asked.countDown();
                        try {
                            release.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return new LlmResponse("Your lease ends on August 31, 2026.", List.of());
                    }

                    @Override
                    public boolean testConnection() {
                        return true;
                    }
                };
        useModel(new ScriptedLlmClientFactory(slow));
        onFxThread(() -> controller.onAddFolder(docs));
        awaitFiles("dentist.txt", "lecture.pdf", "photo.bin", "corrupt.txt");

        onFxThread(() -> controller.onAskSubmitted("When does my lease end?"));
        assertThat(asked.await(30, TimeUnit.SECONDS)).isTrue();
        // While the model is answering, another conversation is started.
        onFxThread(() -> controller.onNewConversation());
        release.countDown();

        // The answer has been handled once the input is enabled again.
        awaitFx(() -> !input().isDisable(), () -> "the input enabled after the answer arrived");
        assertThat(detailTexts(".answer Text")).isEmpty();
        assertThat(detailTexts(".request")).isEmpty();
        assertThat(detailTexts(".conversation-empty")).containsExactly(DetailPane.ASK_A_QUESTION);
    }

    @Test
    void askFallsBackToInstantSearchWhenTheModelIsUnavailable() throws Exception {
        useModel(new ScriptedLlmClientFactory(new LlmException("No OpenRouter API key.")));
        onFxThread(() -> controller.onAddFolder(docs));
        awaitFiles("dentist.txt", "lecture.pdf", "photo.bin", "corrupt.txt");

        onFxThread(() -> controller.onAskSubmitted("merge sort"));
        awaitDetail(".notice");
        assertThat(detailTexts(".notice").get(0))
                .startsWith("Note: " + FindAnythingService.MODEL_UNAVAILABLE)
                .contains("No OpenRouter API key.");
        assertThat(detailTexts(".citation-verified")).isEmpty();
        assertThat(shownFiles(window)).containsExactly("lecture.pdf");
        assertThat(onFxThread(() -> input().isDisable())).isFalse();
    }

    @Test
    void aSavedConversationIsListedReopenedAndContinued() throws Exception {
        Path lecture = docs.resolve("lecture.pdf");
        Path dentist = docs.resolve("dentist.txt");
        useModel(new ScriptedLlmClientFactory(mergeSortScript(lecture, dentist)));
        onFxThread(() -> controller.onAddFolder(docs));
        awaitFiles("dentist.txt", "lecture.pdf", "photo.bin", "corrupt.txt");
        onFxThread(() -> controller.onAskSubmitted("How fast is merge sort?"));
        awaitDetail(".answer");
        String id = service.listConversations().get(0).getId();

        // A fresh window, as after a restart: the menu lists the conversation and reopens it.
        useModel(new ScriptedLlmClientFactory(mergeSortScript(lecture, dentist)));
        List<MenuItem> items =
                onFxThread(() -> ((MenuButton) window.lookup(".conversations")).getItems());
        assertThat(items).hasSize(1);
        assertThat(items.get(0).getText()).endsWith("  How fast is merge sort?");
        onFxThread(() -> items.get(0).fire());
        assertThat(window.getMode()).isEqualTo(SearchMode.ASK);
        assertThat(detailTexts(".request")).containsExactly("How fast is merge sort?");
        assertThat(detailTexts(".citation-neutral")).containsExactly("[1]", "[2]");
        assertThat(detailTexts(".citation-verified")).isEmpty();
        assertThat(detailTexts(".source .detail-meta"))
                .containsExactly(DetailPane.NOT_REVERIFIED, DetailPane.NOT_REVERIFIED);
        assertThat(shownFiles(window)).contains("lecture.pdf");

        // The next request continues the reopened conversation.
        onFxThread(() -> controller.onAskSubmitted("And when is the dentist?"));
        awaitFx(
                () -> window.getDetailPane().lookupAll(".answer").size() == 2,
                () -> "the second answer");
        assertThat(detailTexts(".request"))
                .containsExactly("How fast is merge sort?", "And when is the dentist?");
        assertThat(
                        service.openConversation(id).getMessages().stream()
                                .filter(message -> message.role() == Message.Role.USER)
                                .map(Message::content))
                .containsExactly("How fast is merge sort?", "And when is the dentist?");
        assertThat(service.listConversations()).hasSize(1);
    }

    @Test
    void aChipMarksItsFolderLocalModelOnlyAndShowsTheMark() throws Exception {
        onFxThread(() -> controller.onAddFolder(docs));
        awaitFiles("dentist.txt", "lecture.pdf", "photo.bin", "corrupt.txt");
        assertThat(chips(window)).containsExactly("docs");

        CheckMenuItem item = localOnlyItem(window);
        assertThat(item.isSelected()).isFalse();
        onFxThread(
                () -> {
                    item.setSelected(true);
                    item.fire();
                });
        assertThat(chips(window)).containsExactly("docs (local model only)");
        assertThat(localOnlyItem(window).isSelected()).isTrue();
        assertThat(service.getLocalOnlyFolders()).containsExactly(docs);

        onFxThread(() -> controller.onSetLocalOnly(docs, false));
        assertThat(chips(window)).containsExactly("docs");
        assertThat(service.getLocalOnlyFolders()).isEmpty();

        // A folder marked inside it from the CLI shows on the chip too.
        service.setLocalOnly(docs.resolve("private"), true);
        onFxThread(() -> controller.onAddFolder(home.resolve("missing"))); // any refresh
        assertThat(chips(window)).containsExactly("docs (local model only inside)");
        assertThat(error(window)).startsWith("No such file or folder");
    }

    @Test
    void aReadOnlyProcessCannotChangeTheLocalOnlyMark() throws Exception {
        onFxThread(() -> controller.onAddFolder(docs));
        awaitFiles("dentist.txt", "lecture.pdf", "photo.bin", "corrupt.txt");
        FindAnythingService second = newService();
        try {
            assertThat(second.open(false)).isEqualTo(IndexMode.READ_ONLY);
            MainWindow[] other = new MainWindow[1];
            GuiController[] otherController = new GuiController[1];
            Stage[] otherStage = new Stage[1];
            onFxThread(
                    () -> {
                        other[0] = new MainWindow();
                        otherController[0] = new GuiController(second, other[0]);
                        otherStage[0] = new Stage();
                        other[0].show(otherStage[0]);
                    });
            try {
                awaitFx(
                        () -> statusNow(other[0]).startsWith(MainWindow.READ_ONLY_STATUS),
                        () -> "read-only status");
                assertThat(onFxThread(() -> localOnlyItemNow(other[0]).isDisable())).isTrue();
                onFxThread(() -> otherController[0].onSetLocalOnly(docs, true));
                assertThat(error(other[0])).contains("read-only");
                assertThat(second.getLocalOnlyFolders()).isEmpty();
            } finally {
                onFxThread(() -> otherStage[0].hide());
            }
        } finally {
            second.close();
        }
    }

    /** The first chip's "Local model only" menu item, read on the JavaFX thread. */
    static CheckMenuItem localOnlyItem(MainWindow window) throws Exception {
        return onFxThread(() -> localOnlyItemNow(window));
    }

    /** As {@link #localOnlyItem}, for code that already runs on the JavaFX thread. */
    static CheckMenuItem localOnlyItemNow(MainWindow window) {
        return (CheckMenuItem)
                ((MenuButton) window.lookup(".chip"))
                        .getItems().stream()
                                .filter(item -> item instanceof CheckMenuItem)
                                .findFirst()
                                .orElseThrow();
    }

    // ------------------------------------------------------------------ the settings dialog

    <T extends Node> T inDialog(String selector) throws Exception {
        return onFxThread(
                () -> {
                    @SuppressWarnings("unchecked")
                    T node = (T) window.getSettingsDialog().getDialogPane().lookup(selector);
                    return node;
                });
    }

    String testResult() throws Exception {
        Label label = inDialog(".test-result");
        return onFxThread(label::getText);
    }

    @Test
    void settingsDialogTestsTheBackendAndSavesItWhenItAnswers() throws Exception {
        // Shown as the settings are now: the cloud backend from the environment, with its key.
        ChoiceBox<BackendType> backend = inDialog(".backend-choice");
        Label resultLabel = inDialog(".test-result");
        TextField modelName = inDialog(".model-name");
        Label keyLine = inDialog(".detail-meta");
        assertThat(onFxThread(backend::getValue)).isEqualTo(BackendType.CLOUD);
        assertThat(onFxThread(() -> modelName.getText())).isEqualTo("vendor/model");
        assertThat(onFxThread(keyLine::getText)).isEqualTo(SettingsDialog.KEY_SET);

        onFxThread(
                () -> {
                    backend.setValue(BackendType.LOCAL);
                    modelName.setText("llama");
                    ((Button) window.getSettingsDialog().getDialogPane().lookup(".test-connection"))
                            .fire();
                });
        assertThat(onFxThread(keyLine::isVisible)).isFalse();
        awaitFx(
                () -> !resultLabel.getText().equals(SettingsDialog.TESTING),
                () -> "the connection test's result");
        assertThat(testResult()).startsWith("Connected.").contains("local model llama");
        assertThat(service.getModelSettings().backendType()).isEqualTo(BackendType.LOCAL);
        assertThat(service.getModelSettings().modelName()).isEqualTo("llama");
    }

    @Test
    void aFailedConnectionTestSavesNothing() throws Exception {
        useModel(
                new ScriptedLlmClientFactory(
                        new ScriptedLlmClient(
                                new LlmException("OpenRouter rejected the API key."))));
        TextField modelName = inDialog(".model-name");
        Label resultLabel = inDialog(".test-result");
        onFxThread(
                () -> {
                    modelName.setText("vendor/other");
                    ((Button) window.getSettingsDialog().getDialogPane().lookup(".test-connection"))
                            .fire();
                });
        awaitFx(
                () -> !resultLabel.getText().equals(SettingsDialog.TESTING),
                () -> "the connection test's result");
        assertThat(testResult()).isEqualTo("OpenRouter rejected the API key.");
        assertThat(service.getModelSettings().modelName()).isEqualTo("vendor/model");
        assertThat(onFxThread(() -> resultLabel.getStyleClass().contains("unverified"))).isTrue();
    }

    @Test
    void aLongTestResultWrapsAndLeavesTheControlsTheirWidth() throws Exception {
        Button testConnection = inDialog(".test-connection");
        ChoiceBox<BackendType> backend = inDialog(".backend-choice");
        Label resultLabel = inDialog(".test-result");
        String message =
                "Connected. New conversations use the cloud model vendor/a-model-with-a-long-name."
                        + " Conversations that are already open keep the model they started with.";
        onFxThread(
                () -> {
                    DialogPane pane = window.getSettingsDialog().getDialogPane();
                    window.getSettingsDialog().showTestResult(true, "Connected.");
                    pane.applyCss();
                    pane.resize(pane.prefWidth(-1), pane.prefHeight(-1));
                    pane.layout();
                });
        double lineHeight = onFxThread(resultLabel::getHeight);
        onFxThread(
                () -> {
                    DialogPane pane = window.getSettingsDialog().getDialogPane();
                    window.getSettingsDialog().showTestResult(true, message);
                    pane.applyCss();
                    pane.resize(pane.prefWidth(-1), pane.prefHeight(-1));
                    pane.layout();
                });

        assertThat(onFxThread(testConnection::getWidth))
                .isGreaterThanOrEqualTo(onFxThread(() -> testConnection.prefWidth(-1)) - 0.5);
        assertThat(onFxThread(backend::getWidth))
                .isGreaterThanOrEqualTo(onFxThread(() -> backend.prefWidth(-1)) - 0.5);
        assertThat(onFxThread(resultLabel::getHeight)).isGreaterThan(lineHeight * 1.5);
    }

    @Test
    void settingsDialogTogglesRedactionAndShowsThePrivacyLog() throws Exception {
        List<CheckBox> boxes =
                onFxThread(
                        () ->
                                window
                                        .getSettingsDialog()
                                        .getDialogPane()
                                        .lookupAll(".redaction-toggle")
                                        .stream()
                                        .map(node -> (CheckBox) node)
                                        .toList());
        assertThat(boxes)
                .extracting(CheckBox::getText)
                .containsExactly("private-key", "card-number", "sin", "api-key");
        assertThat(boxes).allMatch(CheckBox::isSelected);

        CheckBox sin = boxes.get(2);
        onFxThread(sin::fire); // off
        assertThat(service.getRedactionCategories()).containsEntry("sin", false);
        assertThat(Files.readString(home.resolve("app/settings.json"))).contains("\"sin\"");
        CheckBox sinAgain =
                onFxThread(
                        () ->
                                window
                                        .getSettingsDialog()
                                        .getDialogPane()
                                        .lookupAll(".redaction-toggle")
                                        .stream()
                                        .map(node -> (CheckBox) node)
                                        .filter(box -> box.getText().equals("sin"))
                                        .findFirst()
                                        .orElseThrow());
        assertThat(onFxThread(sinAgain::isSelected)).isFalse();
        onFxThread(sinAgain::fire); // on again
        assertThat(service.getRedactionCategories()).containsEntry("sin", true);

        // The log holds text from the user's files, so it is hidden until asked for.
        TextArea log = inDialog(".privacy-log");
        Button showLog = inDialog(".show-privacy-log");
        Button refreshLog = inDialog(".refresh-log");
        assertThat(onFxThread(() -> log.isVisible() || log.isManaged())).isFalse();
        assertThat(onFxThread(() -> refreshLog.isVisible() || refreshLog.isManaged())).isFalse();
        assertThat(onFxThread(showLog::getText)).isEqualTo(SettingsDialog.SHOW_LOG);

        // Shown: the log as it is now, with "Refresh" beside a button that hides it again.
        onFxThread(showLog::fire);
        assertThat(onFxThread(() -> log.isVisible() && log.isManaged())).isTrue();
        assertThat(onFxThread(() -> refreshLog.isVisible() && refreshLog.isManaged())).isTrue();
        assertThat(onFxThread(showLog::getText)).isEqualTo(SettingsDialog.HIDE_LOG);
        assertThat(onFxThread(() -> log.getText())).isEqualTo(SettingsDialog.NOTHING_SENT);

        // Refreshed after a cloud request.
        onFxThread(() -> controller.onAskSubmitted("Is anything due this week?"));
        awaitDetail(".answer");
        assertThat(onFxThread(() -> log.getText())).isEqualTo(SettingsDialog.NOTHING_SENT);
        onFxThread(refreshLog::fire);
        assertThat(onFxThread(() -> log.getText()))
                .startsWith("1. ")
                .contains("vendor/model")
                .contains("Redacted: nothing")
                .contains("[user] Is anything due this week?");

        // Hidden again by the same button: the text is dropped with it.
        onFxThread(showLog::fire);
        assertThat(onFxThread(() -> log.isVisible() || log.isManaged())).isFalse();
        assertThat(onFxThread(() -> refreshLog.isVisible() || refreshLog.isManaged())).isFalse();
        assertThat(onFxThread(showLog::getText)).isEqualTo(SettingsDialog.SHOW_LOG);
        assertThat(onFxThread(() -> log.getText())).isEqualTo(SettingsDialog.NOTHING_SENT);

        // Shown once more, then the window is closed: hidden as well.
        onFxThread(showLog::fire);
        assertThat(onFxThread(() -> log.getText())).startsWith("1. ");
        onFxThread(
                () ->
                        Event.fireEvent(
                                window.getSettingsDialog(),
                                new DialogEvent(
                                        window.getSettingsDialog(), DialogEvent.DIALOG_HIDDEN)));
        assertThat(onFxThread(() -> log.isVisible() || log.isManaged())).isFalse();
        assertThat(onFxThread(() -> log.getText())).isEqualTo(SettingsDialog.NOTHING_SENT);
        assertThat(onFxThread(showLog::getText)).isEqualTo(SettingsDialog.SHOW_LOG);
    }
}
