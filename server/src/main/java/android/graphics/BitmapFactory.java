package android.graphics;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Iterator;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

/**
 * Lightweight JVM compatibility layer for android.graphics.BitmapFactory.
 */
public final class BitmapFactory {
    static {
        if (System.getProperty("java.awt.headless") == null) {
            System.setProperty("java.awt.headless", "true");
        }
    }

    public static class Options {
        public boolean inJustDecodeBounds;
        public int inSampleSize = 1;
        public Bitmap.Config inPreferredConfig = Bitmap.Config.ARGB_8888;
        public int outWidth = -1;
        public int outHeight = -1;
        public String outMimeType;
    }

    public static Bitmap decodeByteArray(byte[] data, int offset, int length) {
        return decodeByteArray(data, offset, length, null);
    }

    public static Bitmap decodeByteArray(byte[] data, int offset, int length, Options opts) {
        if (data == null || offset < 0 || length <= 0 || offset + length > data.length) {
            return null;
        }
        return decodeStream(new ByteArrayInputStream(data, offset, length), null, opts);
    }

    public static Bitmap decodeStream(InputStream is) {
        return decodeStream(is, null, null);
    }

    public static Bitmap decodeStream(InputStream is, Rect outPadding, Options opts) {
        if (is == null) return null;
        try (ImageInputStream iis = ImageIO.createImageInputStream(is)) {
            if (iis == null) return null;
            Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) return null;
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis, true, true);
                int w = reader.getWidth(0);
                int h = reader.getHeight(0);
                if (opts != null) {
                    opts.outWidth = w;
                    opts.outHeight = h;
                    String fmt = reader.getFormatName();
                    opts.outMimeType = fmt != null ? "image/" + fmt.toLowerCase() : null;
                    if (opts.inJustDecodeBounds) return null;
                }
                int sample = opts != null && opts.inSampleSize > 1 ? opts.inSampleSize : 1;
                int effW = Math.max(1, (w + sample - 1) / sample);
                int effH = Math.max(1, (h + sample - 1) / sample);
                Bitmap.validateBounds(effW, effH);
                ImageReadParam param = reader.getDefaultReadParam();
                if (sample > 1) {
                    param.setSourceSubsampling(sample, sample, 0, 0);
                }
                BufferedImage img = reader.read(0, param);
                if (img == null) return null;
                Bitmap.Config cfg = opts != null && opts.inPreferredConfig != null
                        ? opts.inPreferredConfig
                        : Bitmap.Config.ARGB_8888;
                return new Bitmap(img, cfg);
            } finally {
                reader.dispose();
            }
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }
}
