package qupath.ext.ciconfluence;

import javafx.concurrent.Task;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.canvas.Canvas;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Separator;
import javafx.scene.control.SelectionMode;
import javafx.scene.control.TextField;
import javafx.scene.image.ImageView;
import javafx.embed.swing.SwingFXUtils;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.web.WebView;
import javafx.stage.FileChooser;
import javafx.stage.Window;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

final class ConfluenceDialogs {
    private static final ButtonType APPLY = new ButtonType("Save step", ButtonBar.ButtonData.OK_DONE);
    private static final ButtonType RUN = new ButtonType("Run measurement", ButtonBar.ButtonData.OK_DONE);
    record Request(ConfluenceSettings settings, List<ProjectImageEntry<BufferedImage>> entries) {}

    static Optional<Request> configure(QuPathGUI gui, Window owner, ImageData<BufferedImage> sample,
                                       ConfluenceSettings defaults, boolean standalone) {
        var dialog = new Dialog<Request>();
        dialog.setTitle(standalone ? "CI Confluence" : "CI Confluence · Workflow settings");
        dialog.setResizable(true);
        if (owner != null) dialog.initOwner(owner);
        var project = gui == null ? null : gui.getProject();
        var pane = dialog.getDialogPane();
        var error = note("");
        error.setStyle("-fx-text-fill: #cf6257;");
        var form = new Form(project, sample, defaults, error);
        var content = new VBox(10, heading("CI Confluence"));
        var entries = new ListView<ProjectImageEntry<BufferedImage>>();
        if (standalone) {
            if (project == null || project.getImageList().isEmpty()) throw new IllegalStateException("Open a project that contains images.");
            entries.getItems().setAll(project.getImageList());
            entries.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);
            entries.setPrefHeight(102);
            entries.setCellFactory(view -> new ListCell<>() {
                @Override protected void updateItem(ProjectImageEntry<BufferedImage> item, boolean empty) {
                    super.updateItem(item, empty);
                    setText(empty || item == null ? null : item.getImageName());
                }
            });
            var current = sample == null ? null : project.getEntry(sample);
            if (current != null) entries.getSelectionModel().select(current);
            else entries.getSelectionModel().selectFirst();
            content.getChildren().addAll(note("Select the project images or HCS fields to measure."), entries);
        }
        content.getChildren().addAll(form.view, error);
        var scroll = new ScrollPane(content);
        scroll.setFitToWidth(true);
        scroll.setPrefViewportWidth(670);
        scroll.setPrefViewportHeight(640);
        content.setPadding(new Insets(10));
        pane.setContent(scroll);
        var accept = standalone ? RUN : APPLY;
        pane.getButtonTypes().setAll(accept, ButtonType.CANCEL);
        var chosen = new Request[1];
        pane.lookupButton(accept).addEventFilter(javafx.event.ActionEvent.ACTION, event -> {
            try {
                var images = List.copyOf(entries.getSelectionModel().getSelectedItems());
                if (standalone && images.isEmpty()) throw new IllegalArgumentException("Select at least one project image.");
                chosen[0] = new Request(form.read(), images);
                ConfluenceRun.loadClassifier(project, chosen[0].settings());
            } catch (Exception problem) { error.setText(message(problem)); event.consume(); }
        });
        dialog.setResultConverter(button -> button == accept ? chosen[0] : null);
        dialog.setOnHidden(event -> form.close());
        return dialog.showAndWait();
    }

    static void runStandalone(QuPathGUI gui) {
        try {
            configure(gui, gui.getStage(), gui.getImageData(), ConfluenceSettings.DEFAULTS, true).ifPresent(request -> {
                var project = gui.getProject();
                var pane = new Dialog<Void>();
                pane.initOwner(gui.getStage());
                pane.setTitle("CI Confluence · Measuring");
                var progress = new ProgressBar();
                progress.setPrefWidth(390);
                var text = note("Preparing images…");
                pane.getDialogPane().setContent(new VBox(10, heading("CI Confluence"), progress, text));
                pane.getDialogPane().getButtonTypes().setAll(ButtonType.CANCEL);
                var task = new Task<Path>() {
                    @Override protected Path call() throws Exception {
                        var base = Files.createDirectories(project.getPath().getParent().resolve("ci-confluence"));
                        var folder = Files.createTempDirectory(base, "run-");
                        ConfluenceRun.run(project, request.entries(), request.settings(), folder, null, this::isCancelled,
                                (fraction, detail) -> { updateProgress(fraction, 1); updateMessage(detail); });
                        return folder.resolve(ConfluenceReport.HTML);
                    }
                };
                progress.progressProperty().bind(task.progressProperty());
                text.textProperty().bind(task.messageProperty());
                pane.setOnCloseRequest(event -> { if (!task.isDone()) task.cancel(); });
                task.setOnSucceeded(event -> { pane.close(); showResults(gui.getStage(), task.getValue()); });
                task.setOnFailed(event -> { pane.close(); alert(gui.getStage(), task.getException()); });
                pane.show();
                Thread.ofVirtual().name("ci-confluence-run").start(task);
            });
        } catch (Exception error) { alert(gui.getStage(), error); }
    }

    static void showResults(Window owner, Path report) {
        if (!Files.isRegularFile(report)) throw new IllegalArgumentException("The confluence report is unavailable.");
        var dialog = new Dialog<Void>();
        if (owner != null) dialog.initOwner(owner);
        dialog.initModality(javafx.stage.Modality.NONE);
        dialog.setTitle("CI Confluence results");
        dialog.setResizable(true);
        var web = new WebView();
        // Archived reports can predate the system-ui fallback for JavaFX WebKit.
        String css="html,body,button,select,input,option,svg text{font-family:'Segoe UI','Helvetica Neue',Arial,sans-serif!important}body{font-size:13px!important}";
        web.getEngine().setUserStyleSheetLocation("data:text/css;base64,"+
                java.util.Base64.getEncoder().encodeToString(css.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        web.getEngine().load(report.toUri().toASCIIString());
        var folder = new Button("Open report folder", icon(18));
        folder.setOnAction(event -> QuPathGUI.openInBrowser(report.getParent().toUri().toASCIIString()));
        var view = new VBox(5, folder, web);
        VBox.setVgrow(web, Priority.ALWAYS);
        dialog.getDialogPane().setContent(view);
        dialog.getDialogPane().setPrefSize(1000, 730);
        dialog.getDialogPane().getButtonTypes().setAll(ButtonType.CLOSE);
        dialog.setOnHidden(event -> web.getEngine().load(null));
        dialog.show();
    }

    static Canvas icon(int size) {
        var image = new Canvas(size, size);
        var g = image.getGraphicsContext2D();
        g.scale(size / 18.0, size / 18.0);
        g.setFill(Color.web("#176d64"));
        g.fillRoundRect(0, 0, 18, 18, 6, 6);
        g.setStroke(Color.web("#cbf5df"));
        g.setFill(Color.web("#cbf5df"));
        g.strokeRoundRect(3.5, 3.5, 11, 11, 2, 2);
        g.fillOval(5, 5, 4, 4);
        g.fillOval(9, 8, 4, 5);
        g.fillOval(5, 10, 3, 3);
        return image;
    }

    private static HBox heading(String name) {
        var title = new Label(name);
        title.setStyle("-fx-font-size: 19px; -fx-font-weight: bold;");
        var header = new HBox(8, icon(29), title, CiGuide.help());
        header.setAlignment(Pos.CENTER_LEFT);
        return header;
    }

    private static Label note(String value) { var label = new Label(value); label.setWrapText(true); return label; }
    private static String message(Throwable error) { return java.util.Objects.toString(error.getMessage(), error.getClass().getSimpleName()); }
    private static void alert(Window owner, Throwable error) {
        var alert = new Alert(Alert.AlertType.ERROR, message(error));
        if (owner != null) alert.initOwner(owner);
        alert.setHeaderText("CI Confluence");
        alert.show();
    }

    private static final class Form {
        private final VBox view;
        private final ComboBox<ConfluenceSettings.Method> method = new ComboBox<>();
        private final ComboBox<String> channel = new ComboBox<>();
        private final ComboBox<String> classifier = new ComboBox<>();
        private final TextField classifierFile, foreground, cellClass, downsample, sigma, threshold;
        private final TextField include, exclude, z, first, last, roiFrame, focus, jump;
        private final CheckBox masks = new CheckBox("Save a binary PNG mask for each measured frame");
        private Task<ConfluenceMasks.Frame> preview;

        Form(Project<BufferedImage> project, ImageData<BufferedImage> sample, ConfluenceSettings d, Label error) {
            method.getItems().setAll(ConfluenceSettings.Method.values()); method.setValue(d.method());
            var methodRow = new GridPane();
            methodRow.setHgap(12); methodRow.setVgap(6);
            row(methodRow, 0, "Method", method);
            channel.setEditable(true);
            if (sample != null) channel.getItems().setAll(sample.getServer().getMetadata().getChannels().stream().map(c -> c.getName()).toList());
            channel.setPromptText("Automatic phase channel");
            channel.setValue(d.channel());
            row(methodRow, 1, "Image channel", channel);

            downsample = field(d.downsample()); sigma = field(d.sigma()); threshold = field(d.threshold());
            var texture = new GridPane(); texture.setHgap(12); texture.setVgap(6);
            row(texture, 0, "Texture scale (measurement pixels)", sigma);
            row(texture, 1, "Local contrast threshold", threshold);

            if (project != null) try { classifier.getItems().setAll(project.getPixelClassifiers().getNames()); }
            catch (java.io.IOException problem) { error.setText(message(problem)); }
            classifier.setValue(d.classifier());
            classifierFile = field(d.classifierFile()); foreground = field(d.foreground()); cellClass = field(d.cellClass());
            var chooseFile = new Button("Browse…", icon(16));
            chooseFile.setOnAction(event -> {
                var chooser = new FileChooser(); chooser.setTitle("Open pixel classifier JSON");
                chooser.getExtensionFilters().setAll(new FileChooser.ExtensionFilter("QuPath classifier (JSON)", "*.json"));
                var file = chooser.showOpenDialog(chooseFile.getScene().getWindow());
                if (file != null) classifierFile.setText(file.getAbsolutePath());
            });
            var pathRow = new HBox(5, classifierFile, chooseFile); HBox.setHgrow(classifierFile, Priority.ALWAYS);
            var saved = new GridPane(); saved.setHgap(12); saved.setVgap(6);
            row(saved, 0, "Project classifier", classifier); row(saved, 1, "Or classifier JSON", pathRow);
            row(saved, 2, "Foreground class", foreground);
            var cells = new GridPane(); cells.setHgap(12);
            cellClass.setPromptText("Use all QuPath cells"); row(cells, 0, "Full-mask object class", cellClass);
            method.valueProperty().addListener((obs, previous, next) -> visibility(texture, saved, cells));
            visibility(texture, saved, cells);

            include = field(d.include()); exclude = field(d.exclude());
            include.setPromptText("Whole field"); exclude.setPromptText("None");
            z = field(d.z()); first = field(d.first()); last = field(d.last()); roiFrame = field(d.roiFrame());
            focus = field(d.focusLimit()); jump = field(d.jumpLimit());
            var region = new GridPane(); region.setHgap(12); region.setVgap(6);
            row(region, 0, "Downsample", downsample); row(region, 1, "Z plane", z);
            row(region, 2, "First time point", first); row(region, 3, "Last time point (0 = final)", last);
            row(region, 4, "Reference time point for area annotations", roiFrame);
            row(region, 5, "Include annotation class", include); row(region, 6, "Exclude annotation class", exclude);
            var qc = new GridPane(); qc.setHgap(12); qc.setVgap(6);
            row(qc, 0, "Warn below focus score (0 = off)", focus);
            row(qc, 1, "Warn above coverage change (percentage points, 0 = off)", jump);
            masks.setSelected(d.masks());

            var previewImage = new ImageView(); previewImage.setFitWidth(410); previewImage.setPreserveRatio(true);
            var previewStatus = note("");
            var previewFrame = new ComboBox<>(javafx.collections.FXCollections.observableArrayList("Early", "Middle", "Late"));
            previewFrame.setValue("Early");
            var show = new Button("Preview", icon(16)); show.setDisable(sample == null);
            show.setOnAction(event -> {
                try {
                    var config = read();
                    var model = ConfluenceRun.loadClassifier(project, config);
                    if (preview != null) preview.cancel();
                    int n = sample.getServer().nTimepoints(), from = config.first(), to = config.last() == 0 ? n : Math.min(n, config.last());
                    int t = switch (previewFrame.getValue()) { case "Middle" -> from + (to - from) / 2; case "Late" -> to; default -> from; };
                    var job = new Task<ConfluenceMasks.Frame>() {
                        @Override protected ConfluenceMasks.Frame call() throws Exception {
                            try (var engine = new ConfluenceMasks(sample, model, config)) { return engine.measure(t - 1, this::isCancelled); }
                        }
                    };
                    preview = job;
                    error.setText(""); previewStatus.setText("Measuring preview…");
                    job.setOnSucceeded(done -> {
                        if (preview != job) return;
                        var measured = job.getValue();
                        previewImage.setImage(SwingFXUtils.toFXImage(ConfluenceRun.overlay(measured, 410), null));
                        previewStatus.setText(String.format(java.util.Locale.ROOT, "Time %d · %.2f%% covered", t, 100.0 * measured.occupied() / measured.samples()));
                    });
                    job.setOnFailed(done -> { if (preview == job) { previewStatus.setText(""); error.setText(message(job.getException())); } });
                    Thread.ofVirtual().name("ci-confluence-preview").start(job);
                } catch (Exception problem) { error.setText(message(problem)); }
            });
            view = new VBox(9, methodRow, texture, saved, cells, new Separator(), region,
                    note("Area annotations on the reference Z/T plane are held fixed across the series."), qc, masks,
                    new HBox(7, previewFrame, show, previewStatus), previewImage);
        }

        private void visibility(GridPane texture, GridPane saved, GridPane cells) {
            visible(texture, method.getValue() == ConfluenceSettings.Method.TEXTURE);
            visible(saved, method.getValue() == ConfluenceSettings.Method.PIXEL_CLASSIFIER);
            visible(cells, method.getValue() == ConfluenceSettings.Method.CELLS);
        }

        private static void visible(GridPane pane, boolean show) { pane.setManaged(show); pane.setVisible(show); }
        private static TextField field(Object initial) { return new TextField(java.util.Objects.toString(initial, "")); }
        private static void row(GridPane grid, int i, String label, javafx.scene.Node input) {
            var text = note(label);
            text.setLabelFor(input);
            grid.addRow(i, text, input);
            GridPane.setHgrow(input, Priority.ALWAYS);
        }
        private static int integer(TextField text) { return Integer.parseInt(text.getText().strip()); }
        private static double number(TextField text) { return Double.parseDouble(text.getText().strip().replace(',', '.')); }

        private ConfluenceSettings read() {
            try {
                return new ConfluenceSettings(method.getValue(), channel.getEditor().getText(), integer(downsample), number(sigma), number(threshold),
                        classifier.getValue(), classifierFile.getText(), foreground.getText(), cellClass.getText(), include.getText(), exclude.getText(),
                        integer(z), integer(first), integer(last), integer(roiFrame), masks.isSelected(), number(focus), number(jump));
            } catch (NumberFormatException error) { throw new IllegalArgumentException("Enter valid numbers in the measurement settings."); }
        }

        void close() { if (preview != null) preview.cancel(); }
    }

    private ConfluenceDialogs() {}
}
