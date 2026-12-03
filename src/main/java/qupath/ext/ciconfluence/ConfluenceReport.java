package qupath.ext.ciconfluence;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class ConfluenceReport {
    static final String HTML = "confluence.html";
    static final String ARCHIVE = "confluence.zip";
    private static final com.google.gson.Gson JSON = new GsonBuilder().setPrettyPrinting().create();
    private record Item(String file, String kind, String title) {}

    static void write(Path directory, ConfluenceRun.Report report) throws IOException {
        fields(directory.resolve("confluence-fields.csv"), report.fields());
        wells(directory.resolve("confluence-wells.csv"), report.wells());
        Files.writeString(directory.resolve("settings.json"), JSON.toJson(report.settings()));
        var measured = report.fields().stream().filter(ConfluenceRun.Field::measured).count();
        var flagged = report.fields().stream().filter(field -> field.measured() && !field.flag().isEmpty()).count();
        var summary = "%d measured frames, %d skipped frames, %d flagged frames.%n"
                .formatted(measured, report.fields().size() - measured, flagged);
        Files.writeString(directory.resolve("summary.txt"), summary);
        try (var template = ConfluenceReport.class.getResourceAsStream("report.html")) {
            if (template == null) throw new IOException("Confluence report template is missing.");
            var html = new String(template.readAllBytes(), StandardCharsets.UTF_8);
            Files.writeString(directory.resolve(HTML), html.replace("%%REPORT%%", JSON.toJson(report)));
        }
        var artifacts = new ArrayList<>(List.of(new Item("confluence-fields.csv", "table", "Field confluence"),
                new Item("confluence-wells.csv", "table", "Well confluence")));
        if (measured > 0) {
            Files.writeString(directory.resolve("growth-curves.svg"), curves(report.wells()));
            artifacts.add(new Item("growth-curves.svg", "plot", "Confluence growth curves"));
        }
        for (var field : report.fields().stream().filter(row -> row.overlay() != null).limit(9).toList())
            artifacts.add(new Item(field.overlay(), "image", field.sample().image() + " · Time " + field.t()));
        archive(directory, artifacts, summary);
    }

    private static void fields(Path file, List<ConfluenceRun.Field> rows) throws IOException {
        try (var writer = Files.newBufferedWriter(file)) {
            writer.write("entry_id,image,plate,plate_source,replicate,well,field,treatment,t,hours,z,channel,grid_width,grid_height,occupied_pixels,valid_pixels,covered_area,valid_area,area_unit,confluence_pct,focus,status,notes,overlay,mask\n");
            for (var f : rows) {
                var s = f.sample();
                writer.write(csv(s.entryId(), s.image(), s.plate(), s.plateSource(), s.replicate(), s.well(), s.field(),
                        s.treatment(), f.t(), f.hours(), f.z(), f.channel(), f.gridWidth(), f.gridHeight(),
                        f.occupied(), f.valid(), f.coveredArea(), f.validArea(), f.unit(), f.percent(), f.focus(),
                        f.measured() ? "MEASURED" : "SKIPPED", f.flag(), f.overlay(), f.mask()));
                writer.newLine();
            }
        }
    }

    private static void wells(Path file, List<ConfluenceRun.Well> rows) throws IOException {
        try (var writer = Files.newBufferedWriter(file)) {
            writer.write("plate,plate_source,replicate,well,treatment,t,hours,area_unit,measured_fields,skipped_fields,covered_area,valid_area,confluence_pct\n");
            for (var w : rows) {
                writer.write(csv(w.plate(), w.plateSource(), w.replicate(), w.well(), w.treatment(), w.t(), w.hours(),
                        w.unit(), w.fields(), w.skipped(), w.coveredArea(), w.validArea(), w.percent()));
                writer.newLine();
            }
        }
    }

    private static String csv(Object... values) {
        return Arrays.stream(values).map(value -> "\"" + Objects.toString(value, "").replace("\"", "\"\"") + "\"")
                .collect(java.util.stream.Collectors.joining(","));
    }

    private static String curves(List<ConfluenceRun.Well> wells) {
        var values = wells.stream().filter(well -> well.percent() != null).toList();
        boolean timeCalibrated = values.stream().allMatch(well -> well.hours() != null);
        var groups = new LinkedHashMap<List<String>, List<ConfluenceRun.Well>>();
        for (var well : values) groups.computeIfAbsent(List.of(well.plateSource(), well.plate(), well.replicate(), well.well(), well.unit()),
                ignored -> new ArrayList<>()).add(well);
        double low = values.stream().mapToDouble(well -> timeCalibrated ? well.hours() : well.t()).min().orElse(0);
        double high = values.stream().mapToDouble(well -> timeCalibrated ? well.hours() : well.t()).max().orElse(1);
        double extent = high > low ? high - low : 1;
        var svg = new StringBuilder("""
                <svg xmlns="http://www.w3.org/2000/svg" width="880" height="470" viewBox="0 0 880 470">
                <rect width="100%" height="100%" fill="#fff"/>
                <g font-family="Arial,sans-serif" fill="#172f2e" font-size="13">
                <text x="56" y="31" font-size="19">Confluence over time</text>
                <text x="56" y="53">Each line represents a well. See the report to select plates and wells.</text>
                <path d="M62 64v320h768" fill="none" stroke="#1c3937"/>
                """);
        for (int p = 0; p <= 100; p += 20) {
            int y = 384 - (int)(3.2 * p);
            svg.append("<path d=\"M62 ").append(y).append("h768\" stroke=\"#dce7e5\"/>");
            svg.append("<text x=\"50\" text-anchor=\"end\" y=\"").append(y + 4).append("\">").append(p).append("%</text>");
        }
        String[] palette = {"#177568", "#544f9c", "#be6129", "#207eaa", "#a84f75", "#728228"};
        int color = 0;
        for (var entry : groups.entrySet()) {
            var data = entry.getValue();
            data.sort(Comparator.comparingDouble(well -> timeCalibrated ? well.hours() : well.t()));
            var points = new ArrayList<String>();
            for (var well : data) {
                double x = 62 + 768 * ((timeCalibrated ? well.hours() : well.t()) - low) / extent;
                double y = 384 - 3.2 * well.percent();
                points.add(String.format(Locale.ROOT, "%.2f,%.2f", x, y));
            }
            var stroke = palette[color++ % palette.length];
            if (points.size() == 1) {
                var point = points.getFirst().split(",");
                svg.append("<circle r=\"4\" cx=\"").append(point[0]).append("\" cy=\"").append(point[1]).append("\" fill=\"").append(stroke).append("\"/>");
            } else svg.append("<polyline fill=\"none\" stroke=\"").append(stroke).append("\" stroke-width=\"2\" points=\"")
                    .append(String.join(" ", points)).append("\"/>");
        }
        for (int i = 0; i <= 4; i++) {
            int x = 62 + 192 * i;
            double label = (high - low) * i / 4 + low;
            svg.append(String.format(Locale.ROOT, "<text x=\"%d\" y=\"408\" text-anchor=\"middle\">%.2f</text>", x, label));
            if (high == low) break;
        }
        return svg.append("<text x=\"446\" y=\"440\" text-anchor=\"middle\">")
                .append(timeCalibrated ? "Acquisition time (h)" : "Time point (1-based)").append("</text></g></svg>").toString();
    }

    private static void archive(Path directory, List<Item> items, String summary) throws IOException {
        try (var zip = new ZipOutputStream(Files.newOutputStream(directory.resolve(ARCHIVE)), StandardCharsets.UTF_8)) {
            var manifest = new JsonObject();
            manifest.addProperty("version", 1);
            manifest.addProperty("started_at", Instant.now().toString());
            manifest.addProperty("python_version", "CI Confluence Java");
            manifest.addProperty("exit_code", 0);
            manifest.addProperty("measurement_snapshots", false);
            manifest.addProperty("has_results", true);
            var artifacts = new JsonArray();
            int index = 0;
            for (var item : items) {
                var file = directory.resolve(item.file());
                var entry = "results/" + (++index) + "/" + file.getFileName();
                zip.putNextEntry(new ZipEntry(entry));
                Files.copy(file, zip);
                zip.closeEntry();
                var definition = new JsonObject();
                definition.addProperty("kind", item.kind());
                definition.addProperty("title", item.title());
                definition.addProperty("path", entry);
                if (item.file().endsWith(".svg")) definition.addProperty("svg", entry);
                artifacts.add(definition);
            }
            manifest.add("artifacts", artifacts);
            text(zip, "request.json", Files.readString(directory.resolve("settings.json")));
            text(zip, "script.py", "# Results produced by CI Confluence's Java measurement engine.\n");
            text(zip, "text.txt", summary);
            text(zip, "run.json", JSON.toJson(manifest));
        }
    }

    private static void text(ZipOutputStream zip, String path, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(path));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private ConfluenceReport() {}
}
