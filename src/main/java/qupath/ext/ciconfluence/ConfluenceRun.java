package qupath.ext.ciconfluence;

import qupath.lib.classifiers.pixel.PixelClassifier;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.PixelCalibration;
import qupath.lib.projects.Project;
import qupath.lib.projects.ProjectImageEntry;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

final class ConfluenceRun {
    record Sample(String entryId, String image, String plate, String plateSource, String replicate,
                  String well, String field, String treatment) {
        static Sample source(ProjectImageEntry<BufferedImage> entry) {
            var m = entry.getMetadata();
            return new Sample(entry.getID(), entry.getImageName(), m.getOrDefault("HCS plate", "Project images"),
                    m.getOrDefault("HCS plate source", ""), m.getOrDefault("HCS replicate", ""),
                    m.getOrDefault("HCS well", entry.getImageName()), m.getOrDefault("HCS field", ""),
                    m.getOrDefault("HCS well content", ""));
        }
    }
    record Field(Sample sample, int t, Double hours, int z, String channel, int gridWidth, int gridHeight,
                 Integer occupied, Integer valid, Double coveredArea, Double validArea, String unit,
                 Double percent, Double focus, String flag, String overlay, String mask) {
        boolean measured() { return percent != null; }
    }
    record Well(String plate, String plateSource, String replicate, String well, String treatment, int t,
                Double hours, String unit, int fields, int skipped, double coveredArea, double validArea, Double percent) {}
    record Report(ConfluenceSettings settings, List<Field> fields, List<Well> wells) {}
    private record WellKey(String plate, String plateSource, String replicate, String well, String treatment,
                           int t, Double hours, String unit) {}
    private static final Pattern SAFE_NAME = Pattern.compile("[^A-Za-z0-9._-]");

    static Report run(Project<BufferedImage> project, List<ProjectImageEntry<BufferedImage>> inputs,
                      ConfluenceSettings options, Path output, Set<String> objectCoverage,
                      BooleanSupplier cancelled, BiConsumer<Double, String> progress) throws Exception {
        if (inputs.isEmpty()) throw new IllegalArgumentException("Choose one or more images.");
        var model = loadClassifier(project, options);
        var rows = new ArrayList<Field>();
        var folders = Files.createDirectories(output.resolve("fields"));
        for (int i = 0; i < inputs.size(); i++) {
            ConfluenceMasks.check(cancelled);
            var entry = inputs.get(i);
            var sample = Sample.source(entry);
            var directory = folders.resolve(String.format(Locale.ROOT, "%04d-%s", i + 1, safe(entry.getImageName())));
            int index = i;
            try {
                var data = entry.readImageData();
                try (var server = data.getServer()) {
                    measure(sample, data, model, options, output, directory, objectCoverage, cancelled,
                            (fraction, label) -> progress.accept((index + fraction) / inputs.size() * .94, label), rows);
                }
            } catch (CancellationException error) { throw error; }
            catch (Exception error) {
                rows.add(skipped(sample, options.first(), null, options, options.channel(), message(error)));
            }
        }
        ConfluenceMasks.check(cancelled);
        var report = new Report(options, List.copyOf(rows), aggregate(rows));
        progress.accept(.95, "Writing confluence results");
        ConfluenceReport.write(output, report);
        progress.accept(1.0, "Confluence report saved");
        return report;
    }

    static PixelClassifier loadClassifier(Project<BufferedImage> project, ConfluenceSettings options) throws IOException {
        if (options.method() != ConfluenceSettings.Method.PIXEL_CLASSIFIER) return null;
        if (!options.classifierFile().isEmpty()) {
            var file = Path.of(options.classifierFile());
            if (!Files.isRegularFile(file) || !file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json"))
                throw new IOException("Choose a QuPath pixel classifier JSON file.");
            return qupath.opencv.ml.pixel.PixelClassifiers.readClassifier(file);
        }
        if (project == null || !project.getPixelClassifiers().getNames().contains(options.classifier()))
            throw new IOException("The project does not contain pixel classifier " + options.classifier());
        return project.getPixelClassifiers().get(options.classifier());
    }

    private static void measure(Sample sample, ImageData<BufferedImage> data, PixelClassifier model,
                                ConfluenceSettings options, Path output, Path directory, Set<String> objectCoverage,
                                BooleanSupplier cancelled, BiConsumer<Double, String> progress, List<Field> rows) throws Exception {
        var server = data.getServer();
        int first = options.first(), last = options.last() == 0 ? server.nTimepoints() : Math.min(options.last(), server.nTimepoints());
        var calibration = server.getPixelCalibration();
        int selected = Math.max(1, last - first + 1);
        if (options.method() == ConfluenceSettings.Method.CELLS && objectCoverage != null && !objectCoverage.contains(sample.entryId())) {
            for (int t = first; t <= Math.max(first, last); t++)
                rows.add(skipped(sample, t, hours(calibration, t), options, options.channel(), "No object coverage routed to this field"));
            return;
        }
        ConfluenceMasks frameInput;
        try { frameInput = new ConfluenceMasks(data, model, options); }
        catch (IOException error) {
            for (int t = first; t <= Math.max(first, last); t++)
                rows.add(skipped(sample, t, hours(calibration, t), options, options.channel(), message(error)));
            return;
        }
        try (var masks = frameInput) {
            var thumbnails = new LinkedHashSet<>(List.of(first, first + (last - first) / 2, last));
            double previous = Double.NaN;
            for (int t = first; t <= last; t++) {
                ConfluenceMasks.check(cancelled);
                progress.accept((double)(t - first) / selected, sample.image() + " · Time " + t);
                var hours = hours(calibration, t);
                ConfluenceMasks.Frame frame;
                try { frame = masks.measure(t - 1, cancelled); }
                catch (IOException error) { rows.add(skipped(sample, t, hours, options, masks.channelName(), message(error))); continue; }
                var grid = frame.grid();
                var tags = new ArrayList<String>();
                if (options.focusLimit() > 0 && frame.focus() < options.focusLimit()) tags.add("Low focus score");
                double pct = 100.0 * frame.occupied() / frame.samples();
                if (options.jumpLimit() > 0 && Math.abs(pct - previous) > options.jumpLimit()) tags.add("Large change in coverage");
                previous = pct;
                double weight = grid.pixelWeight();
                boolean calibrated = calibration.hasPixelSizeMicrons();
                if (calibrated) weight *= calibration.getPixelWidthMicrons() * calibration.getPixelHeightMicrons();
                String overlay = null, mask = null;
                if (options.masks() || thumbnails.contains(t)) {
                    Files.createDirectories(directory);
                    var stem = String.format(Locale.ROOT, "z%03d-t%04d", options.z(), t);
                    if (thumbnails.contains(t)) {
                        var path = directory.resolve(stem + "-overlay.png");
                        writeOverlay(frame, path);
                        overlay = relative(output, path);
                    }
                    if (options.masks()) {
                        var path = directory.resolve(stem + "-mask.png");
                        writeMask(frame, path);
                        mask = relative(output, path);
                    }
                }
                rows.add(new Field(sample, t, hours, options.z(), masks.channelName(), grid.width(), grid.height(),
                        frame.occupied(), frame.samples(), frame.occupied() * weight, frame.samples() * weight,
                        calibrated ? "um2" : "native px2", pct, frame.focus(), String.join(" · ", tags), overlay, mask));
            }
        }
    }

    static Double hours(PixelCalibration calibration, int t) {
        if (t <= 0 || calibration.nTimepoints() < t || calibration.getTimeUnit() == null) return null;
        double value = calibration.getTimepoint(t - 1) * calibration.getTimeUnit().toNanos(1) / 3.6e12;
        return Double.isFinite(value) ? value : null;
    }

    private static Field skipped(Sample sample, int t, Double hours, ConfluenceSettings options, String channel, String reason) {
        return new Field(sample, t, hours, options.z(), channel, 0, 0, null, null, null, null,
                "", null, null, reason, null, null);
    }

    static List<Well> aggregate(List<Field> rows) {
        record Position(String plate, String source, String replicate, String well) {}
        var units = new LinkedHashMap<Position, Set<String>>();
        for (var field : rows) if (field.measured()) {
            var s = field.sample();
            units.computeIfAbsent(new Position(s.plate(), s.plateSource(), s.replicate(), s.well()), ignored -> new LinkedHashSet<>()).add(field.unit());
        }
        // Never combine calibrated and uncalibrated areas. Include skipped fields when a well has a single valid area unit.
        var groups = new LinkedHashMap<WellKey, List<Field>>();
        for (var field : rows) {
            var s = field.sample();
            var available = units.getOrDefault(new Position(s.plate(), s.plateSource(), s.replicate(), s.well()), Set.of());
            var unit = field.measured() ? field.unit() : available.size() == 1 ? available.iterator().next() : "";
            var key = new WellKey(s.plate(), s.plateSource(), s.replicate(), s.well(), s.treatment(), field.t(), field.hours(), unit);
            groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(field);
        }
        var output = new ArrayList<Well>();
        groups.forEach((key, fields) -> {
            int n = 0;
            double occupied = 0, valid = 0;
            for (var field : fields) if (field.measured()) { n++; occupied += field.coveredArea(); valid += field.validArea(); }
            output.add(new Well(key.plate(), key.plateSource(), key.replicate(), key.well(), key.treatment(),
                    key.t(), key.hours(), key.unit(), n, fields.size() - n, occupied, valid, valid > 0 ? 100 * occupied / valid : null));
        });
        output.sort(Comparator.comparing(Well::plate).thenComparing(Well::replicate).thenComparing(Well::well).thenComparingInt(Well::t));
        return output;
    }

    private static void writeMask(ConfluenceMasks.Frame frame, Path path) throws IOException {
        var grid = frame.grid();
        var image = new BufferedImage(grid.width(), grid.height(), BufferedImage.TYPE_BYTE_GRAY);
        var data = ((DataBufferByte)image.getRaster().getDataBuffer()).getData();
        for (int i = 0; i < data.length; i++) data[i] = frame.foreground()[i] == 0 ? 0 : (byte) 255;
        ImageIO.write(image, "png", path.toFile());
    }

    static BufferedImage overlay(ConfluenceMasks.Frame frame, int maxWidth) {
        var grid = frame.grid();
        double ratio = Math.min(1, (double) maxWidth / grid.width());
        int width = Math.max(1, (int) Math.round(grid.width() * ratio));
        int height = Math.max(1, (int) Math.round(grid.height() * ratio));
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        var samples = new float[Math.ceilDiv(frame.pixels().length, Math.max(1, frame.pixels().length / 4096))];
        int stride = Math.max(1, frame.pixels().length / 4096), size = 0;
        for (int i = 0; i < frame.pixels().length; i += stride) if (frame.valid()[i] != 0) samples[size++] = frame.pixels()[i];
        Arrays.sort(samples, 0, size);
        double low = size == 0 ? 0 : samples[(int) ((size - 1) * .01)];
        double high = size == 0 ? 1 : samples[(int) ((size - 1) * .99)];
        if (!(high > low)) high = low + 1;
        var rgb = new int[width * height];
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
            int i = y * grid.height() / height * grid.width() + x * grid.width() / width;
            int value = (int) Math.round(255 * Math.clamp((frame.pixels()[i] - low) / (high - low), 0, 1));
            rgb[y * width + x] = frame.valid()[i] == 0 ? ((value / 3) * 0x010101)
                    : frame.foreground()[i] != 0 ? (value / 2 << 16) | (127 + value / 2 << 8) | (40 + value / 2)
                    : value * 0x010101;
        }
        image.setRGB(0, 0, width, height, rgb, 0, width);
        return image;
    }

    private static void writeOverlay(ConfluenceMasks.Frame frame, Path path) throws IOException {
        ImageIO.write(overlay(frame, 420), "png", path.toFile());
    }

    static String relative(Path parent, Path path) { return parent.relativize(path).toString().replace('\\', '/'); }
    private static String safe(String value) { return SAFE_NAME.matcher(value.substring(0, Math.min(65, value.length()))).replaceAll("_"); }
    private static String message(Throwable error) { return java.util.Objects.toString(error.getMessage(), error.getClass().getSimpleName()); }
    private ConfluenceRun() {}
}
