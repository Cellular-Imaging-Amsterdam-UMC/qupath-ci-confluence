package qupath.ext.ciconfluence;

import javafx.application.Platform;
import javafx.scene.control.MenuItem;
import qupath.lib.common.Version;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.gui.extensions.QuPathExtension;

public final class CIConfluenceExtension implements QuPathExtension {
    @Override public void installExtension(QuPathGUI gui) {
        if (!Platform.isFxApplicationThread()) { Platform.runLater(() -> installExtension(gui)); return; }
        var menu = gui.getMenu("Extensions>CI Confluence", true);
        if (menu.getItems().stream().anyMatch(item -> "Measure confluence…".equals(item.getText()))) return;
        menu.setGraphic(ConfluenceDialogs.icon(18));
        var action = new MenuItem("Measure confluence…", ConfluenceDialogs.icon(18));
        action.setOnAction(event -> ConfluenceDialogs.runStandalone(gui));
        menu.getItems().add(action);
        CiGuide.install(gui, menu);
    }

    @Override public String getName() { return "CI Confluence"; }
    @Override public String getDescription() { return "Measure cell coverage over time in images and HCS plates."; }
    @Override public Version getQuPathVersion() { return Version.parse("0.7.0"); }
}
