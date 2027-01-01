package android.graphics;

import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Lightweight JVM compatibility layer for android.graphics.Canvas.
 */
public class Canvas {
    private Bitmap target;
    private final Deque<AffineTransform> transformStack = new ArrayDeque<>();
    private AffineTransform currentTransform = new AffineTransform();

    public Canvas() {}

    public Canvas(Bitmap bitmap) {
        setBitmap(bitmap);
    }

    public void setBitmap(Bitmap bitmap) {
        this.target = bitmap;
        this.transformStack.clear();
        this.currentTransform.setToIdentity();
    }

    public int getWidth() {
        return target != null ? target.getWidth() : 0;
    }

    public int getHeight() {
        return target != null ? target.getHeight() : 0;
    }

    public int save() {
        int count = transformStack.size() + 1;
        transformStack.push(new AffineTransform(currentTransform));
        return count;
    }

    public void restore() {
        if (!transformStack.isEmpty()) {
            currentTransform = transformStack.pop();
        }
    }

    public void translate(float dx, float dy) {
        currentTransform.translate(dx, dy);
    }

    public void scale(float sx, float sy) {
        currentTransform.scale(sx, sy);
    }

    public void scale(float sx, float sy, float px, float py) {
        currentTransform.translate(px, py);
        currentTransform.scale(sx, sy);
        currentTransform.translate(-px, -py);
    }

    public void rotate(float degrees) {
        currentTransform.rotate(Math.toRadians(degrees));
    }

    public void rotate(float degrees, float px, float py) {
        currentTransform.rotate(Math.toRadians(degrees), px, py);
    }

    public void drawColor(int color) {
        if (target == null) return;
        BufferedImage dst = target.backingImage();
        Graphics2D g = dst.createGraphics();
        try {
            g.setColor(new Color(color, true));
            g.fillRect(0, 0, dst.getWidth(), dst.getHeight());
        } finally {
            g.dispose();
        }
    }

    public void drawBitmap(Bitmap bitmap, float left, float top, Paint paint) {
        if (target == null || bitmap == null) return;
        drawBitmap(
                bitmap,
                new Rect(0, 0, bitmap.getWidth(), bitmap.getHeight()),
                new RectF(left, top, left + bitmap.getWidth(), top + bitmap.getHeight()),
                paint);
    }

    public void drawBitmap(Bitmap bitmap, Rect src, Rect dst, Paint paint) {
        if (target == null || bitmap == null || dst == null) return;
        drawBitmap(bitmap, src, new RectF(dst), paint);
    }

    public void drawBitmap(Bitmap bitmap, Rect src, RectF dst, Paint paint) {
        if (target == null || bitmap == null || dst == null) return;
        BufferedImage srcImg = bitmap.backingImage();
        BufferedImage dstImg = target.backingImage();
        int sx1 = src != null ? src.left : 0;
        int sy1 = src != null ? src.top : 0;
        int sx2 = src != null ? src.right : srcImg.getWidth();
        int sy2 = src != null ? src.bottom : srcImg.getHeight();
        int dx1 = Math.round(dst.left);
        int dy1 = Math.round(dst.top);
        int dx2 = Math.round(dst.right);
        int dy2 = Math.round(dst.bottom);
        if (sx1 >= sx2 || sy1 >= sy2 || dx1 >= dx2 || dy1 >= dy2) return;

        Graphics2D g = dstImg.createGraphics();
        try {
            if (!currentTransform.isIdentity()) {
                g.transform(currentTransform);
            }
            if (paint != null) {
                if (paint.isFilterBitmap()) {
                    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                }
                if (paint.isAntiAlias()) {
                    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                }
                if (paint.getAlpha() < 255) {
                    g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, paint.getAlpha() / 255f));
                }
            }
            g.drawImage(srcImg, dx1, dy1, dx2, dy2, sx1, sy1, sx2, sy2, null);
        } finally {
            g.dispose();
        }
    }
}
