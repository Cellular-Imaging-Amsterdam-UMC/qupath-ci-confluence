package qupath.ext.ciconfluence;

import com.google.gson.JsonObject;
import javafx.stage.Window;
import qupath.lib.gui.QuPathGUI;
import qupath.lib.images.ImageData;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

public final class WorkflowConfluence {
    public static JsonObject configure(QuPathGUI gui, Window owner, ImageData<BufferedImage> sample, JsonObject settings) {
        return ConfluenceDialogs.configure(gui, owner, sample, ConfluenceSettings.read(settings), false)
                .map(request -> request.settings().json()).orElse(null);
    }

    public static void validateRunSettings(JsonObject settings) { ConfluenceSettings.read(settings); }

    public static List<ProjectImageEntry<BufferedImage>> run(QuPathGUI gui, Project<BufferedImage> project,
            List<ProjectImageEntry<BufferedImage>> entries, JsonObject settings, Path output,
            BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        Set<String> coverage = null;
        if (settings.has("objectInputIds")) {
            coverage = new HashSet<>();
            for (var item : settings.getAsJsonArray("objectInputIds")) coverage.add(item.getAsString());
        }
        ConfluenceRun.run(project, entries, ConfluenceSettings.read(settings), output, coverage, cancelled, progress);
        return entries;
    }

    public static void showResults(QuPathGUI gui, Window owner, Path report) { ConfluenceDialogs.showResults(owner, report); }

    private WorkflowConfluence() {}
}
