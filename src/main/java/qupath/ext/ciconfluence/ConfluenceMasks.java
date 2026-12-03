package qupath.ext.ciconfluence;

import qupath.lib.classifiers.pixel.PixelClassifier;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageServer;
import qupath.lib.images.servers.ImageServerMetadata.ChannelType;
import qupath.lib.objects.PathObject;
import qupath.lib.regions.RegionRequest;
import qupath.lib.roi.RoiTools;
import qupath.opencv.ml.pixel.PixelClassifierTools;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

final class ConfluenceMasks implements AutoCloseable {
    private static final int MAX_RAW_PIXELS = 16_000_000;
    private static final int MAX_GRID_PIXELS = 8_000_000;

    record Grid(int width, int height, int nativeWidth, int nativeHeight) {
        int samples() { return width * height; }
        double pixelWeight() { return (double)nativeWidth / width * nativeHeight / height; }
    }
    record Frame(Grid grid, float[] pixels, byte[] foreground, byte[] valid, int occupied, int samples, double focus) {}

    private final ImageData<BufferedImage> image;
    private final ImageServer<BufferedImage> server;
    private final ImageServer<BufferedImage> classifier;
    private final ConfluenceSettings options;
    private final Grid grid;
    private final int band;
    private final int classIndex;
    private final byte[] valid;
    private final float[] kernel;

    ConfluenceMasks(ImageData<BufferedImage> image, PixelClassifier model, ConfluenceSettings options) throws IOException {
        this.image = image;
        this.options = options;
        server = image.getServer();
        if (options.z() > server.nZSlices() || options.first() > server.nTimepoints()
                || options.roiFrame() > server.nTimepoints() && (!options.include().isEmpty() || !options.exclude().isEmpty()))
            throw new IOException("The selected Z plane, time range or ROI reference frame is outside this image.");
        band = channel();
        var width = Math.ceilDiv(server.getWidth(), options.downsample());
        var height = Math.ceilDiv(server.getHeight(), options.downsample());
        if ((long) width * height > MAX_GRID_PIXELS) throw new IOException("Increase the downsample for this image.");
        grid = new Grid(width, height, server.getWidth(), server.getHeight());
        valid = validMask();
        kernel = kernel(options.sigma());
        var prepared = model == null ? null : PixelClassifierTools.createPixelClassificationServer(image, model);
        try {
            classIndex = prepared == null ? -1 : classIndex(prepared);
        } catch (IOException | RuntimeException error) {
            try { prepared.close(); } catch (Exception close) { error.addSuppressed(close); }
            throw error;
        }
        classifier = prepared;
    }

    String channelName() { return server.getChannel(band).getName(); }

    private int channel() throws IOException {
        if (options.channel().isEmpty()) {
            for (int c = 0; c < server.nChannels(); c++)
                if (server.getChannel(c).getName().toLowerCase(java.util.Locale.ROOT).contains("phase")) return c;
            return 0;
        }
        var indices = new ArrayList<Integer>();
        for (int c = 0; c < server.nChannels(); c++) if (server.getChannel(c).getName().equals(options.channel())) indices.add(c);
        if (indices.size() != 1) throw new IOException("Missing or ambiguous channel " + options.channel());
        return indices.getFirst();
    }

    private int classIndex(ImageServer<BufferedImage> classifier) throws IOException {
        var metadata = classifier.getMetadata();
        if (metadata.getChannelType() != ChannelType.CLASSIFICATION && metadata.getChannelType() != ChannelType.PROBABILITY)
            throw new IOException("Select a classification or single-label probability pixel classifier.");
        var matching = metadata.getClassificationLabels().entrySet().stream()
                .filter(entry -> entry.getValue() != null && entry.getValue().toString().equals(options.foreground())).toList();
        if (matching.size() != 1) throw new IOException("Missing or ambiguous foreground class " + options.foreground());
        return matching.getFirst().getKey();
    }

    Frame measure(int t, BooleanSupplier cancelled) throws IOException {
        check(cancelled);
        var missing = image.getProperty("Incucyte missing planes");
        var code = switch (channelName()) { case "Phase contrast" -> "PH"; case "Green" -> "C1"; case "Red" -> "C2"; default -> channelName(); };
        if (missing instanceof String text && java.util.regex.Pattern.compile("(?:^|, )T" + (t + 1)
                + " \\([^)]*\\) " + java.util.regex.Pattern.quote(code) + "(?:, |$)").matcher(text).find())
            throw new IOException("Missing acquisition for " + channelName());
        var pixels = readPixels(t, cancelled);
        byte[] foreground = switch (options.method()) {
            case TEXTURE -> texture(pixels, cancelled);
            case PIXEL_CLASSIFIER -> classify(t, cancelled);
            case CELLS -> cells(t);
        };
        int occupied = 0, samples = 0;
        for (int i = 0; i < valid.length; i++) {
            if (valid[i] == 0) { foreground[i] = 0; continue; }
            samples++;
            if (foreground[i] != 0) occupied++;
        }
        if (samples == 0) throw new IOException("No valid pixels in the measurement region.");
        return new Frame(grid, pixels, foreground, valid, occupied, samples, focus(pixels));
    }

    private float[] readPixels(int t, BooleanSupplier cancelled) throws IOException {
        // Box average native microscopy fields before computing texture, matching the pilot sampling grid.
        boolean nativePixels = (long) server.getWidth() * server.getHeight() <= MAX_RAW_PIXELS;
        double scale = nativePixels ? 1 : options.downsample();
        var raster = read(server, scale, t).getRaster();
        int width = raster.getWidth(), height = raster.getHeight();
        if (band >= raster.getNumBands()) throw new IOException("Channel metadata differs from image pixels.");
        var pixels = new float[grid.samples()];
        for (int y = 0; y < grid.height(); y++) {
            if (y % 32 == 0) check(cancelled);
            int y0 = y * height / grid.height();
            int y1 = Math.min(height, Math.max(y0 + 1, (y + 1) * height / grid.height()));
            for (int x = 0; x < grid.width(); x++) {
                int x0 = x * width / grid.width();
                int x1 = Math.min(width, Math.max(x0 + 1, (x + 1) * width / grid.width()));
                double sum = 0;
                int n = 0;
                for (int yy = y0; yy < y1; yy++) for (int xx = x0; xx < x1; xx++) {
                    var value = raster.getSampleDouble(xx, yy, band);
                    if (Double.isFinite(value)) { sum += value; n++; }
                }
                if (n == 0) throw new IOException("Non-finite image pixels on the measurement grid.");
                pixels[y * grid.width() + x] = (float) (sum / n);
            }
        }
        return pixels;
    }

    private BufferedImage read(ImageServer<BufferedImage> target, double scale, int t) throws IOException {
        if (t >= target.nTimepoints() || options.z() > target.nZSlices()) throw new IOException("Missing classified plane.");
        var region = target.readRegion(RegionRequest.createInstance(target.getPath(), scale, 0, 0,
                target.getWidth(), target.getHeight(), options.z() - 1, t));
        if (region == null) throw new IOException("Image server returned no pixels.");
        return region;
    }

    private byte[] texture(float[] pixels, BooleanSupplier cancelled) {
        var firstMoment = smooth(pixels, cancelled);
        var squared = new float[pixels.length];
        for (int i = 0; i < pixels.length; i++) squared[i] = pixels[i] * pixels[i];
        var secondMoment = smooth(squared, cancelled);
        var result = new byte[pixels.length];
        double floor = server.getPixelType().getUpperBound().doubleValue() * .06;
        if (server.getPixelType().isFloatingPoint()) {
            double peak = 0;
            for (float pixel : pixels) peak = Math.max(peak, Math.abs(pixel));
            floor = Math.max(1e-12, peak * .06);
        }
        double threshold2 = options.threshold() * options.threshold();
        for (int i = 0; i < result.length; i++) {
            double mean = firstMoment[i];
            double denominator = Math.max(Math.abs(mean), floor);
            if (secondMoment[i] - mean * mean >= threshold2 * denominator * denominator) result[i] = 1;
        }
        return result;
    }

    private byte[] classify(int t, BooleanSupplier cancelled) throws IOException {
        var result = new byte[grid.samples()];
        var raster = read(classifier, Math.max(options.downsample(), classifier.getDownsampleForResolution(0)), t).getRaster();
        boolean probability = classifier.getMetadata().getChannelType() == ChannelType.PROBABILITY;
        if (probability && classIndex >= raster.getNumBands()) throw new IOException("Classifier output has no foreground probability band.");
        int width = raster.getWidth(), height = raster.getHeight();
        for (int y = 0; y < grid.height(); y++) {
            if (y % 32 == 0) check(cancelled);
            int yy = Math.min(height - 1, (int) ((y + .5) * height / grid.height()));
            for (int x = 0; x < grid.width(); x++) {
                int xx = Math.min(width - 1, (int) ((x + .5) * width / grid.width()));
                int index = raster.getSample(xx, yy, 0);
                if (probability) {
                    index = 0;
                    for (int k = 1; k < raster.getNumBands(); k++)
                        if (raster.getSampleDouble(xx, yy, k) > raster.getSampleDouble(xx, yy, index)) index = k;
                }
                if (index == classIndex) result[y * grid.width() + x] = 1;
            }
        }
        return result;
    }

    private byte[] cells(int t) {
        Collection<PathObject> candidates = options.cellClass().isEmpty() ? image.getHierarchy().getCellObjects()
                : image.getHierarchy().getFlattenedObjectList(null);
        return rasterize(candidates, t, object -> options.cellClass().isEmpty() || classMatches(object, options.cellClass()));
    }

    private byte[] validMask() throws IOException {
        var annotations = image.getHierarchy().getAnnotationObjects();
        int reference = options.roiFrame() - 1;
        byte[] mask;
        if (options.include().isEmpty()) {
            mask = new byte[grid.samples()];
            Arrays.fill(mask, (byte) 1);
        } else {
            if (annotations.stream().noneMatch(object -> onPlane(object, reference) && classMatches(object, options.include())))
                throw new IOException("No inclusion annotation of class " + options.include() + " on the ROI reference frame.");
            mask = rasterize(annotations, reference, object -> classMatches(object, options.include()));
        }
        if (!options.exclude().isEmpty()) {
            var excluded = rasterize(annotations, reference, object -> classMatches(object, options.exclude()));
            for (int i = 0; i < mask.length; i++) if (excluded[i] == 1) mask[i] = 0;
        }
        return mask;
    }

    private byte[] rasterize(Collection<PathObject> objects, int t, Predicate<PathObject> filter) {
        var bitmap = new BufferedImage(grid.width(), grid.height(), BufferedImage.TYPE_BYTE_GRAY);
        var graphics = bitmap.createGraphics();
        try {
            graphics.scale((double) grid.width() / grid.nativeWidth(), (double) grid.height() / grid.nativeHeight());
            graphics.setColor(Color.WHITE);
            for (var object : objects) if (onPlane(object, t) && filter.test(object)) graphics.fill(RoiTools.getShape(object.getROI()));
        } finally { graphics.dispose(); }
        var raster = bitmap.getRaster();
        var values = (byte[]) raster.getDataElements(0, 0, grid.width(), grid.height(), null);
        for (int i = 0; i < values.length; i++) values[i] = values[i] == 0 ? (byte) 0 : (byte) 1;
        return values;
    }

    private boolean onPlane(PathObject object, int t) {
        var roi = object.getROI();
        return roi != null && roi.isArea() && roi.getZ() == options.z() - 1 && roi.getT() == t;
    }

    private static boolean classMatches(PathObject object, String classification) {
        return object.getPathClass() != null && classification.equals(object.getPathClass().toString());
    }

    private float[] smooth(float[] input, BooleanSupplier cancelled) {
        int w = grid.width(), h = grid.height(), radius = kernel.length / 2;
        var rows = new float[input.length];
        var result = new float[input.length];
        for (int y = 0; y < h; y++) {
            if (y % 32 == 0) check(cancelled);
            for (int x = 0; x < w; x++) {
                float sum = 0;
                for (int k = -radius; k <= radius; k++) sum += kernel[k + radius] * input[y * w + reflect(x + k, w)];
                rows[y * w + x] = sum;
            }
        }
        for (int y = 0; y < h; y++) {
            if (y % 32 == 0) check(cancelled);
            for (int k = -radius; k <= radius; k++) {
                int base = reflect(y + k, h) * w;
                float weight = kernel[k + radius];
                for (int x = 0; x < w; x++) result[y * w + x] += weight * rows[base + x];
            }
        }
        return result;
    }

    private static int reflect(int index, int size) {
        if (index >= 0 && index < size) return index;
        if (size == 1) return 0;
        int period = 2 * size - 2;
        int folded = Math.floorMod(index, period);
        return folded < size ? folded : period - folded;
    }

    private static float[] kernel(double sigma) {
        int radius = (int) Math.round(4 * sigma);
        var result = new float[2 * radius + 1];
        double sum = 0;
        for (int i = -radius; i <= radius; i++) {
            result[i + radius] = (float) Math.exp(-i * i / (2 * sigma * sigma));
            sum += result[i + radius];
        }
        for (int i = 0; i < result.length; i++) result[i] /= (float) sum;
        return result;
    }

    private double focus(float[] pixels) {
        int width = grid.width(), height = grid.height();
        double sum = 0, squares = 0, lap = 0, lapSquares = 0;
        int count = 0;
        for (int y = 1; y < height - 1; y++) for (int x = 1; x < width - 1; x++) {
            int i = y * width + x;
            if (valid[i] == 0 || valid[i - 1] == 0 || valid[i + 1] == 0 || valid[i - width] == 0 || valid[i + width] == 0) continue;
            double value = pixels[i];
            double edge = pixels[i-1] + pixels[i+1] + pixels[i-width] + pixels[i+width] - 4 * value;
            sum += value; squares += value * value;
            lap += edge; lapSquares += edge * edge;
            count++;
        }
        double variance = squares * count - sum * sum;
        return variance > 0 ? Math.max(0, (lapSquares * count - lap * lap) / variance) : 0;
    }

    static void check(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
    }

    @Override public void close() throws Exception { if (classifier != null) classifier.close(); }
}
