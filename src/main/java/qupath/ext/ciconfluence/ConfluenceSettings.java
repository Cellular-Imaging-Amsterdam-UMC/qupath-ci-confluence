package qupath.ext.ciconfluence;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

public record ConfluenceSettings(Method method, String channel, int downsample, double sigma, double threshold,
                                 String classifier, String classifierFile, String foreground, String cellClass,
                                 String include, String exclude, int z, int first, int last, int roiFrame,
                                 boolean masks, double focusLimit, double jumpLimit) {
    public enum Method {
        TEXTURE("Local texture"), PIXEL_CLASSIFIER("QuPath pixel classifier"), CELLS("Existing cell masks");
        private final String label;
        Method(String label) { this.label = label; }
        @Override public String toString() { return label; }
    }

    private static final Gson JSON = new Gson();
    public static final ConfluenceSettings DEFAULTS = new ConfluenceSettings(Method.TEXTURE, "", 2, .8, .070,
            "", "", "Cells", "", "", "", 1, 1, 0, 1, false, 0, 20);

    public ConfluenceSettings {
        if (method == null) throw new IllegalArgumentException("Choose a confluence method.");
        if (downsample < 1 || downsample > 64 || !Double.isFinite(sigma) || sigma < .3 || sigma > 20
                || !Double.isFinite(threshold) || threshold <= 0 || threshold > 1)
            throw new IllegalArgumentException("Choose a valid downsample, texture scale and threshold.");
        if (z < 1 || first < 1 || last < 0 || last != 0 && last < first || roiFrame < 1)
            throw new IllegalArgumentException("Z and T indices are one-based. Use 0 for the final time point.");
        if (!Double.isFinite(focusLimit) || focusLimit < 0 || !Double.isFinite(jumpLimit) || jumpLimit < 0 || jumpLimit > 100)
            throw new IllegalArgumentException("Enter valid focus and change warning limits.");
        channel = clean(channel); classifier = clean(classifier); classifierFile = clean(classifierFile);
        foreground = clean(foreground); cellClass = clean(cellClass); include = clean(include); exclude = clean(exclude);
        if (method == Method.PIXEL_CLASSIFIER && (classifier.isEmpty() && classifierFile.isEmpty() || foreground.isEmpty()))
            throw new IllegalArgumentException("Select a saved pixel classifier and its foreground class.");
    }

    public static ConfluenceSettings read(JsonObject configured) {
        var merged = JSON.toJsonTree(DEFAULTS).getAsJsonObject();
        if (configured != null) configured.entrySet().forEach(entry -> merged.add(entry.getKey(), entry.getValue()));
        return JSON.fromJson(merged, ConfluenceSettings.class);
    }

    JsonObject json() { return JSON.toJsonTree(this).getAsJsonObject(); }
    private static String clean(String value) { return value == null ? "" : value.strip(); }
}
