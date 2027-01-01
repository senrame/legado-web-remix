package android.graphics;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Iterator;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;

/**
 * Lightweight JVM compatibility layer for android.graphics.Bitmap used by
 * book-source imageDecode scripts (e.g. tile-unscrambling comic pages).
 * Enforces strict dimension and pixel-count bounds to prevent OOM abuse.
 */
public final class Bitmap {
    public static final int MAX_DIMENSION = 16_384;
    public static final long MAX_PIXELS = 36_000_000L;

    static {
        if (System.getProperty("java.awt.headless") == null) {
            System.setProperty("java.awt.headless", "true");
        }
    }

    public enum Config {
        ALPHA_8,
        RGB_565,
        ARGB_8888
    }

    public enum CompressFormat {
        JPEG,
        PNG,
        WEBP
    }

    private BufferedImage image;
    private final Config config;
    private boolean recycled;

    Bitmap(BufferedImage image, Config config) {
        validateBounds(image.getWidth(), image.getHeight());
        this.image = image;
        this.config = config != null ? config : Config.ARGB_8888;
    }

    static void validateBounds(int width, int height) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("Bitmap width and height must be > 0");
        }
        if (width > MAX_DIMENSION || height > MAX_DIMENSION) {
            throw new IllegalArgumentException("Bitmap dimensions exceed limit: " + width + "x" + height);
        }
        long pixels = (long) width * (long) height;
        if (pixels > MAX_PIXELS) {
            throw new IllegalArgumentException("Bitmap pixel count exceeds limit: " + pixels);
        }
    }

    private BufferedImage requireImage() {
        if (recycled || image == null) {
            throw new IllegalStateException("Bitmap has been recycled");
        }
        return image;
    }

    BufferedImage backingImage() {
        return requireImage();
    }

    public int getWidth() {
        return requireImage().getWidth();
    }

    public int getHeight() {
        return requireImage().getHeight();
    }

    public Config getConfig() {
        return config;
    }

    public boolean isRecycled() {
        return recycled;
    }

    public void recycle() {
        recycled = true;
        image = null;
    }

    public int getPixel(int x, int y) {
        return requireImage().getRGB(x, y);
    }

    public void setPixel(int x, int y, int color) {
        requireImage().setRGB(x, y, color);
    }

    public void getPixels(int[] pixels, int offset, int stride, int x, int y, int width, int height) {
        requireImage().getRGB(x, y, width, height, pixels, offset, stride);
    }

    public void setPixels(int[] pixels, int offset, int stride, int x, int y, int width, int height) {
        requireImage().setRGB(x, y, width, height, pixels, offset, stride);
    }

    public static Bitmap createBitmap(int width, int height, Config config) {
        validateBounds(width, height);
        Config effective = config != null ? config : Config.ARGB_8888;
        int awtType = effective == Config.RGB_565 ? BufferedImage.TYPE_INT_RGB : BufferedImage.TYPE_INT_ARGB;
        return new Bitmap(new BufferedImage(width, height, awtType), effective);
    }

    public static Bitmap createBitmap(Bitmap src) {
        return createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), null, false);
    }

    public static Bitmap createBitmap(Bitmap source, int x, int y, int width, int height) {
        return createBitmap(source, x, y, width, height, null, false);
    }

    public static Bitmap createBitmap(
            Bitmap source, int x, int y, int width, int height, Matrix m, boolean filter) {
        BufferedImage src = source.requireImage();
        if (x < 0 || y < 0 || width <= 0 || height <= 0
                || x + width > src.getWidth() || y + height > src.getHeight()) {
            throw new IllegalArgumentException("Crop rectangle out of bounds");
        }
        validateBounds(width, height);
        if (m == null || m.isIdentity()) {
            BufferedImage copy = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g = copy.createGraphics();
            try {
                g.drawImage(src, 0, 0, width, height, x, y, x + width, y + height, null);
            } finally {
                g.dispose();
            }
            return new Bitmap(copy, source.config);
        }
        AffineTransform tx = m.toAffineTransform();
        Rectangle2D bounds = tx.createTransformedShape(new Rectangle2D.Double(0, 0, width, height)).getBounds2D();
        int outW = Math.max(1, (int) Math.round(bounds.getWidth()));
        int outH = Math.max(1, (int) Math.round(bounds.getHeight()));
        validateBounds(outW, outH);
        BufferedImage out = new BufferedImage(outW, outH, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        try {
            if (filter) {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            }
            g.translate(-bounds.getX(), -bounds.getY());
            g.transform(tx);
            BufferedImage sub = src.getSubimage(x, y, width, height);
            g.drawImage(sub, 0, 0, null);
        } finally {
            g.dispose();
        }
        return new Bitmap(out, source.config);
    }

    public static Bitmap createScaledBitmap(Bitmap src, int dstWidth, int dstHeight, boolean filter) {
        validateBounds(dstWidth, dstHeight);
        BufferedImage in = src.requireImage();
        BufferedImage out = new BufferedImage(dstWidth, dstHeight, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        try {
            if (filter) {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            }
            g.drawImage(in, 0, 0, dstWidth, dstHeight, null);
        } finally {
            g.dispose();
        }
        return new Bitmap(out, src.config);
    }

    public boolean compress(CompressFormat format, int quality, OutputStream stream) {
        if (format == null || stream == null) return false;
        BufferedImage img = requireImage();
        int q = Math.max(0, Math.min(100, quality));
        try {
            if (format == CompressFormat.JPEG) {
                BufferedImage rgb = img.getType() == BufferedImage.TYPE_INT_RGB ? img : toOpaqueRgb(img);
                Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
                if (!writers.hasNext()) return false;
                ImageWriter writer = writers.next();
                try (ImageOutputStream ios = ImageIO.createImageOutputStream(stream)) {
                    writer.setOutput(ios);
                    ImageWriteParam param = writer.getDefaultWriteParam();
                    if (param.canWriteCompressed()) {
                        param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                        param.setCompressionQuality(q / 100f);
                    }
                    writer.write(null, new IIOImage(rgb, null, null), param);
                    ios.flush();
                } finally {
                    writer.dispose();
                }
                return true;
            }
            // PNG (or WEBP fallback when JDK has no WebP encoder plugin)
            if (format == CompressFormat.WEBP) {
                Iterator<ImageWriter> webpWriters = ImageIO.getImageWritersByFormatName("webp");
                if (webpWriters.hasNext()) {
                    ImageWriter writer = webpWriters.next();
                    try (ImageOutputStream ios = ImageIO.createImageOutputStream(stream)) {
                        writer.setOutput(ios);
                        writer.write(null, new IIOImage(img, null, null), writer.getDefaultWriteParam());
                        ios.flush();
                    } finally {
                        writer.dispose();
                    }
                    return true;
                }
            }
            return ImageIO.write(img, "png", stream);
        } catch (IOException e) {
            return false;
        }
    }

    private static BufferedImage toOpaqueRgb(BufferedImage src) {
        BufferedImage rgb = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = rgb.createGraphics();
        try {
            g.setColor(java.awt.Color.WHITE);
            g.fillRect(0, 0, src.getWidth(), src.getHeight());
            g.drawImage(src, 0, 0, null);
        } finally {
            g.dispose();
        }
        return rgb;
    }
}
