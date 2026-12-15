package qupath.ext.ciconfluence;

import com.google.gson.JsonObject;
import qupath.lib.images.ImageData;
import qupath.lib.images.servers.ImageChannel;
import qupath.lib.images.servers.WrappedBufferedImageServer;
import qupath.lib.objects.PathObjects;
import qupath.lib.objects.classes.PathClass;
import qupath.lib.regions.ImagePlane;
import qupath.lib.roi.ROIs;
import qupath.opencv.ml.pixel.PixelClassifiers;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipFile;

public final class ConfluenceSmoke {
    public static void main(String[] args) throws Exception {
        var plane = ImagePlane.getDefaultPlane();
        var pixels = new BufferedImage(64, 64, BufferedImage.TYPE_BYTE_GRAY);
        for (int y = 0; y < 64; y++) for (int x = 0; x < 64; x++) pixels.getRaster().setSample(x, y, 0, 100);
        try (var source = new WrappedBufferedImageServer("synthetic-confluence", pixels,
                List.of(ImageChannel.getInstance("Phase contrast", 0xffffff)))) {
            var image = new ImageData<>(source);
            try (var texture = new ConfluenceMasks(image, null, ConfluenceSettings.DEFAULTS)) {
                var result = texture.measure(0, () -> false);
                check(result.occupied() == 0 && result.samples() == 1024, "Readable uniform field has zero coverage");
            }
            var include = PathObjects.createAnnotationObject(ROIs.createRectangleROI(0, 0, 48, 64, plane), PathClass.fromString("Region"));
            var exclude = PathObjects.createAnnotationObject(ROIs.createRectangleROI(0, 0, 8, 64, plane), PathClass.fromString("Exclude"));
            var first = PathObjects.createCellObject(ROIs.createRectangleROI(0, 0, 24, 32, plane), null, null);
            var second = PathObjects.createCellObject(ROIs.createRectangleROI(16, 0, 24, 32, plane), null, null);
            image.getHierarchy().addObjects(List.of(include, exclude, first, second));
            var objectSettings = new JsonObject();
            objectSettings.addProperty("method", "CELLS");
            objectSettings.addProperty("include", "Region");
            objectSettings.addProperty("exclude", "Exclude");
            try (var cells = new ConfluenceMasks(image, null, ConfluenceSettings.read(objectSettings))) {
                var result = cells.measure(0, () -> false);
                check(result.samples() == 640 && result.occupied() == 256, "Included area minus exclusions and union of overlapping cells");
            }
            var pixelSettings = new JsonObject();
            pixelSettings.addProperty("method", "PIXEL_CLASSIFIER");
            pixelSettings.addProperty("classifier", "Synthetic");
            pixelSettings.addProperty("foreground", "Cells");
            var classifier = PixelClassifiers.createThresholdClassifier(source.getPixelCalibration(), 0, 95,
                    PathClass.fromString("Background"), PathClass.fromString("Cells"));
            try (var masks = new ConfluenceMasks(image, classifier, ConfluenceSettings.read(pixelSettings))) {
                var result = masks.measure(0, () -> false);
                check(result.samples() == 1024 && result.occupied() == 1024, "Native QuPath pixel classifier produces the expected foreground");
            }
        }

        // Force seams in both directions. The classifier and ROI cross x=512 and y=512.
        var large=new BufferedImage(1093,787,BufferedImage.TYPE_BYTE_GRAY);
        for(int y=0;y<large.getHeight();y++)for(int x=0;x<large.getWidth();x++)
            large.getRaster().setSample(x,y,0,x>=512 && x<1024?200:20);
        try(var src=new WrappedBufferedImageServer("seams",large,List.of(ImageChannel.getInstance("Phase",0xffffff)))){
            var img=new ImageData<>(src);
            var cfg=new JsonObject();cfg.addProperty("downsample",1);cfg.addProperty("method","CELLS");
            var body=ROIs.createRectangleROI(420,425,245,206,plane);
            img.getHierarchy().addObject(PathObjects.createCellObject(body,null,null));
            var mask=Files.createTempDirectory(Path.of(args[0]),"mask-").resolve("mask.png");
            try(var engine=new ConfluenceMasks(img,null,ConfluenceSettings.read(cfg))){
                var result=engine.measure(0,()->false,mask);
                check(result.samples()==1093L*787 && result.occupied()==245L*206,"Seam-crossing cell");
                var raster=javax.imageio.ImageIO.read(mask.toFile()).getRaster();
                for(int y=0;y<787;y++)for(int x=0;x<1093;x++)
                    check(raster.getSample(x,y,0)==(x>=420 && x<665 && y>=425 && y<631 ? 255 : 0),"Streamed PNG");
            }
            cfg.addProperty("method","TEXTURE");
            try(var engine=new ConfluenceMasks(img,null,ConfluenceSettings.read(cfg))){
                var result=engine.measure(0,()->false);
                check(result.occupied()>0 && result.occupied()%787==0,"Texture at both vertical seams");
                check(result.focus()>0,"Global focus includes seam neighbours");
            }
            var inside=PathClass.fromString("Foreground");
            var threshold=PixelClassifiers.createThresholdClassifier(src.getPixelCalibration(),0,100,PathClass.fromString("Background"),inside);
            cfg.addProperty("method","PIXEL_CLASSIFIER");cfg.addProperty("foreground","Foreground");cfg.addProperty("classifier","Threshold");
            try(var engine=new ConfluenceMasks(img,threshold,ConfluenceSettings.read(cfg))){
                check(engine.measure(0,()->false).occupied()==512L*787,"Classifier across both seams");
            }
        }

        var a = new ConfluenceRun.Sample("1", "Field 1", "Plate", "source", "1", "A01", "1", "CTL");
        var b = new ConfluenceRun.Sample("2", "Field 2", "Plate", "source", "1", "A01", "2", "CTL");
        var c = new ConfluenceRun.Sample("3", "Field 3", "Plate", "other", "2", "A01", "1", "CTL");
        var rows = List.of(field(a, 40, 100), field(b, 8, 10), field(c, 9, 10), field(b, null, null));
        var well = ConfluenceRun.aggregate(rows);
        check(well.size() == 2, "Identical wells on two replicates remain separate");
        check(Math.abs(well.getFirst().percent() - 4800.0 / 110) < 1e-10 && well.getFirst().skipped() == 1,
                "Area-weighted well coverage and skipped field count");
        var report = Files.createTempDirectory(Path.of(args[0]), "confluence-core-");
        ConfluenceReport.write(report, new ConfluenceRun.Report(ConfluenceSettings.DEFAULTS, rows, well));
        try (var archive = new ZipFile(report.resolve(ConfluenceReport.ARCHIVE).toFile())) {
            check(archive.getEntry("run.json") != null && archive.getEntry("results/2/confluence-wells.csv") != null,
                    "Analysis-compatible archive with well statistics");
        }
        System.out.println("CI_CONFLUENCE_MASK_ROI_WEIGHT_AND_ARCHIVE_OK");
    }

    private static ConfluenceRun.Field field(ConfluenceRun.Sample sample, Integer covered, Integer area) {
        return new ConfluenceRun.Field(sample, 2, 1.5, 1, "Phase contrast", 64, 64,
                covered==null?null:covered.longValue(),area==null?null:area.longValue(), covered == null ? null : covered.doubleValue(), area == null ? null : area.doubleValue(),
                area == null ? "" : "um2", area == null ? null : 100.0 * covered / area,
                1.0, area == null ? "Missing frame" : "", null, null);
    }

    private static void check(boolean passed, String label) { if (!passed) throw new AssertionError(label); }
}
