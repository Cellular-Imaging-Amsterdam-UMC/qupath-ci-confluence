package qupath.ext.ciconfluence;

import javafx.scene.control.*;
import qupath.lib.gui.QuPathGUI;

final class CiGuide {
    static final String BASE = "https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/";
    static final String GUIDE = BASE + "extensions.html#confluence";

    private static Label badge(String text) {
        var label = new Label(text);
        label.setStyle("-fx-alignment:center;-fx-min-width:18;-fx-min-height:18;-fx-font-size:12px;-fx-font-weight:bold;-fx-background-color:#176d64;-fx-background-radius:5;-fx-text-fill:#d3ffee");
        return label;
    }

    private static MenuItem item(String name, String symbol, Runnable action) {
        var item = new MenuItem(name, badge(symbol));
        item.setOnAction(e -> action.run());
        return item;
    }

    static void install(QuPathGUI gui, Menu menu) {
        var items = menu.getItems();
        menu.getProperties().put("ci.guide", GUIDE);
        items.removeIf(i -> "Open documentation".equals(i.getText()));
        var example = items.stream().filter(i -> "Open example Groovy script".equals(i.getText())).findFirst().orElse(null);
        if (example != null) items.remove(example);
        if (!items.isEmpty() && items.get(items.size()-1) instanceof SeparatorMenuItem) items.remove(items.size()-1);

        validate(menu, "Validate pixel classifiers", () -> {
            var project = gui.getProject();
            if (project == null) throw new IllegalStateException("Open a project first.");
            var models = project.getPixelClassifiers();
            var names = models.getNames();
            if (names.isEmpty()) return "No saved classifiers in this project.";
            for (var name : names)
                if (models.get(name) == null) throw new IllegalArgumentException("Cannot load " + name);
            return "Loaded classifiers: " + String.join(", ", names);
        });
        items.add(new SeparatorMenuItem());
        items.add(example != null ? example : item("Open example Groovy script", "G", () -> {
            var editor = gui.getScriptEditor();
            if (editor == null) {
                new Alert(Alert.AlertType.WARNING, "No script editor available.").show();
                return;
            }
            editor.showScript(menu.getText() + " example.groovy", """
                    // https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/extensions.html#confluence
                    if (getCurrentImageData() == null) { println 'Open a project image first'; return }
                    def server = getCurrentServer()
                    def area = getAnnotationObjects().findAll { it.getROI().isArea() }.sum { it.getROI().getArea() } ?: 0
                    // Whole-image coverage for non-overlapping foreground annotations
                    println 100.0 * area / server.width / server.height
                    """);
        }));
        items.add(item("Open documentation", "?", () -> QuPathGUI.openInBrowser(GUIDE)));
    }


    private static void validate(Menu menu, String title, java.util.concurrent.Callable<String> check) {
        var action = item(title, "✓", () -> {});
        action.setOnAction(event -> {
            action.setDisable(true);
            var task = new javafx.concurrent.Task<String>() {
                @Override protected String call() throws Exception { return check.call(); }
            };
            task.setOnSucceeded(e -> {
                action.setDisable(false);
                var dialog = new Alert(Alert.AlertType.INFORMATION, task.getValue());
                dialog.setHeaderText(menu.getText() + " · " + title);
                dialog.show();
            });
            task.setOnFailed(e -> {
                action.setDisable(false);
                var dialog = new Alert(Alert.AlertType.ERROR, task.getException().toString());
                dialog.setHeaderText(menu.getText() + " · " + title);
                dialog.show();
            });
            Thread.ofVirtual().start(task);
        });
        menu.getItems().add(action);
    }


    static Button help() { return help(null); }

    static Button help(String step) {
        var b = new Button("", badge("?"));
        b.setAccessibleText("Open documentation");
        b.setTooltip(new Tooltip("Open documentation"));
        b.setOnAction(e -> QuPathGUI.openInBrowser(step == null ? GUIDE : BASE+"workflow.html#step-"+step));
        return b;
    }
}
