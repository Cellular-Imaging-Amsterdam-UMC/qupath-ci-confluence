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
    private static final int TILE = 512;

    record Grid(int width, int height, int nativeWidth, int nativeHeight) {
        int samples() { return width * height; }
        double pixelWeight() { return (double)nativeWidth / width * nativeHeight / height; }
    }
    record Frame(Grid grid, Grid preview, float[] pixels, byte[] foreground, byte[] valid, long occupied, long samples, double focus) {}

    private final ImageData<BufferedImage> image;
    private final ImageServer<BufferedImage> server;
    private final ImageServer<BufferedImage> classifier;
    private final ConfluenceSettings options;
    private final Grid full;
    private Grid grid;
    private int ox,oy;
    private double floor;
    private org.locationtech.jts.index.strtree.STRtree objects;
    private final int band;
    private final int classIndex;
    private byte[] valid;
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
        full = new Grid(width, height, server.getWidth(), server.getHeight());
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
        return measure(t,cancelled,null);
    }

    Frame measure(int t,BooleanSupplier cancelled,java.nio.file.Path mask) throws IOException {
        return measure(t,cancelled,mask,p->{});
    }

    Frame measure(int t,BooleanSupplier cancelled,java.nio.file.Path mask,java.util.function.DoubleConsumer progress) throws IOException {
        check(cancelled);
        var missing = image.getProperty("Incucyte missing planes");
        var code = switch (channelName()) { case "Phase contrast" -> "PH"; case "Green" -> "C1"; case "Red" -> "C2"; default -> channelName(); };
        if (missing instanceof String text && java.util.regex.Pattern.compile("(?:^|, )T" + (t + 1)
                + " \\([^)]*\\) " + java.util.regex.Pattern.quote(code) + "(?:, |$)").matcher(text).find())
            throw new IOException("Missing acquisition for " + channelName());
        int w=full.width(),h=full.height();
        double ratio=Math.min(1.0,960.0/Math.max(w,h));
        var preview=new Grid(Math.max(1,(int)Math.round(w*ratio)),Math.max(1,(int)Math.round(h*ratio)),w,h);
        float[] pv=new float[preview.samples()];
        byte[] fg=new byte[pv.length],ok=new byte[pv.length];
        long occupied=0,samples=0;
        var focus=new Focus();
        int halo=options.method()==ConfluenceSettings.Method.TEXTURE?Math.max(1,kernel.length/2):1;
        int rows=mask==null?TILE:Math.max(1,Math.min(TILE,16_777_216/w));
        floor=server.getPixelType().getUpperBound().doubleValue()*.06;
        // The relative floor for floating point must be identical across all tiles.
        boolean needPeak=server.getPixelType().isFloatingPoint() && options.method()==ConfluenceSettings.Method.TEXTURE;
        if(needPeak)floor=1e-12;
        try(var png=mask==null?null:new MaskWriter(mask,w,h)){
            for(int pass=needPeak?0:1;pass<=1;pass++){
                for(int y=0;y<h;){
                    int bottom=y+Math.min(rows,h-y);
                    byte[] stripe=pass==1 && png!=null?new byte[Math.multiplyExact(w,bottom-y)]:null;
                    for(int x=0;x<w;){
                        check(cancelled);
                        int right=x+Math.min(TILE,w-x);
                        ox=Math.max(0,x-halo);oy=Math.max(0,y-halo);
                        int tw=right+Math.min(halo,w-right)-ox,th=bottom+Math.min(halo,h-bottom)-oy;
                        grid=new Grid(tw,th,full.nativeWidth(),full.nativeHeight());
                        var pixels=readPixels(t,cancelled);
                        if(pass==0){
                            for(float value:pixels)floor=Math.max(floor,.06*Math.abs(value));
                            x=right;continue;
                        }
                        valid=validMask();
                        byte[] foreground=switch(options.method()){
                            case TEXTURE -> texture(pixels,cancelled);
                            case PIXEL_CLASSIFIER -> classify(t,cancelled);
                            case CELLS -> cells(t);
                        };
                        for(int gy=y;gy<bottom;gy++){
                            int i=(gy-oy)*tw+x-ox;
                            for(int gx=x;gx<right;gx++,i++){
                                if(valid[i]==0)continue;
                                samples++;
                                if(foreground[i]!=0){
                                    occupied++;
                                    if(stripe!=null)stripe[(gy-y)*w+gx]=(byte)255;
                                }
                                if(gx>0 && gy>0 && gx<w-1 && gy<h-1 && valid[i-1]!=0 && valid[i+1]!=0
                                        && valid[i-tw]!=0 && valid[i+tw]!=0)focus.add(pixels,i,tw);
                            }
                        }
                        // Each thumbnail pixel is sampled once from its global source coordinate.
                        for(int py=(int)Math.ceilDiv((long)y*preview.height(),h);py<preview.height();py++){
                            int gy=(int)((long)py*h/preview.height());if(gy>=bottom)break;
                            for(int px=(int)Math.ceilDiv((long)x*preview.width(),w);px<preview.width();px++){
                                int gx=(int)((long)px*w/preview.width());if(gx>=right)break;
                                int i=(gy-oy)*tw+gx-ox,j=py*preview.width()+px;
                                pv[j]=pixels[i];fg[j]=foreground[i];ok[j]=valid[i];
                            }
                        }
                        x=right;
                    }
                    if(stripe!=null)png.rows(stripe);
                    y=bottom;
                    progress.accept(needPeak?(pass+(double)y/h)/2.0:(double)y/h);
                }
            }
            if(samples==0)throw new IOException("No valid pixels in the measurement region.");
            if(png!=null)png.finish();
        }
        return new Frame(full,preview,pv,fg,ok,occupied,samples,focus.value());
    }

    private float[] readPixels(int t, BooleanSupplier cancelled) throws IOException {
        boolean nativePixels=(long)full.nativeWidth()*full.nativeHeight()<=MAX_RAW_PIXELS;
        var raster=read(server,nativePixels?1:options.downsample(),t).getRaster();
        int width=raster.getWidth(),height=raster.getHeight();
        if(band>=raster.getNumBands())throw new IOException("Channel metadata differs from image pixels.");
        var pixels=new float[grid.samples()];
        int startX=(int)((long)ox*full.nativeWidth()/full.width());
        int startY=(int)((long)oy*full.nativeHeight()/full.height());
        for(int y=0;y<grid.height();y++){
            if(y%32==0)check(cancelled);
            int y0=nativePixels?(int)((long)(y+oy)*full.nativeHeight()/full.height())-startY:Math.min(height-1,y);
            int y1=nativePixels?(int)((long)(y+oy+1)*full.nativeHeight()/full.height())-startY:y0+1;
            for(int x=0;x<grid.width();x++){
                int x0=nativePixels?(int)((long)(x+ox)*full.nativeWidth()/full.width())-startX:Math.min(width-1,x);
                int x1=nativePixels?(int)((long)(x+ox+1)*full.nativeWidth()/full.width())-startX:x0+1;
                double sum=0;int n=0;
                for(int yy=y0;yy<y1;yy++)for(int xx=x0;xx<x1;xx++){
                    double value=raster.getSampleDouble(xx,yy,band);
                    if(Double.isFinite(value)){sum+=value;n++;}
                }
                if(n==0)throw new IOException("Non-finite image pixels on the measurement grid.");
                pixels[y*grid.width()+x]=(float)(sum/n);
            }
        }
        return pixels;
    }

    private BufferedImage read(ImageServer<BufferedImage> target,double scale,int t)throws IOException{
        if(t>=target.nTimepoints()||options.z()>target.nZSlices())throw new IOException("Missing classified plane.");
        int left=(int)((long)ox*full.nativeWidth()/full.width()),top=(int)((long)oy*full.nativeHeight()/full.height());
        int right=(int)((long)(ox+grid.width())*full.nativeWidth()/full.width());
        int bottom=(int)((long)(oy+grid.height())*full.nativeHeight()/full.height());
        var result=target.readRegion(RegionRequest.createInstance(target.getPath(),scale,left,top,right-left,bottom-top,options.z()-1,t));
        if(result==null)throw new IOException("Image server returned no pixels.");
        return result;
    }

    private byte[] texture(float[] pixels, BooleanSupplier cancelled) {
        var firstMoment = smooth(pixels, cancelled);
        var squared = new float[pixels.length];
        for (int i = 0; i < pixels.length; i++) squared[i] = pixels[i] * pixels[i];
        var secondMoment = smooth(squared, cancelled);
        var result = new byte[pixels.length];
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
        if(objects==null){
            objects=new org.locationtech.jts.index.strtree.STRtree();
            var candidates=options.cellClass().isEmpty()?image.getHierarchy().getCellObjects()
                    :image.getHierarchy().getFlattenedObjectList(null);
            for(var object:candidates){
                var r=object.getROI();
                if(r!=null && r.isArea() && (options.cellClass().isEmpty()||classMatches(object,options.cellClass())))
                    objects.insert(new org.locationtech.jts.geom.Envelope(r.getBoundsX(),r.getBoundsX()+r.getBoundsWidth(),
                            r.getBoundsY(),r.getBoundsY()+r.getBoundsHeight()),object);
            }
        }
        double sx=(double)full.nativeWidth()/full.width(),sy=(double)full.nativeHeight()/full.height();
        var box=new org.locationtech.jts.geom.Envelope(ox*sx,(ox+grid.width())*sx,oy*sy,(oy+grid.height())*sy);
        var local=new ArrayList<PathObject>();
        objects.query(box,o->local.add((PathObject)o));
        return rasterize(local,t,object->true);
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
            graphics.translate(-ox,-oy);
            graphics.scale((double) full.width() / full.nativeWidth(), (double) full.height() / full.nativeHeight());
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

    private static final class Focus {
        double sum,squares,lap,lapSquares;
        long count;
        void add(float[] pixels,int i,int width){
            double value=pixels[i];
            double edge=pixels[i-1]+pixels[i+1]+pixels[i-width]+pixels[i+width]-4*value;
            sum+=value;squares+=value*value;lap+=edge;lapSquares+=edge*edge;count++;
        }
        double value(){
            double variance=squares*count-sum*sum;
            return variance>0?Math.max(0,(lapSquares*count-lap*lap)/variance):0;
        }
    }

    static void check(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
    }

    @Override public void close() throws Exception { if (classifier != null) classifier.close(); }
}
