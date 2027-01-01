package android.graphics;

import java.awt.geom.AffineTransform;

public class Matrix {
    private final AffineTransform transform = new AffineTransform();

    public Matrix() {}

    public Matrix(Matrix src) {
        if (src != null) transform.setTransform(src.transform);
    }

    public void reset() {
        transform.setToIdentity();
    }

    public void setTranslate(float dx, float dy) {
        transform.setToTranslation(dx, dy);
    }

    public boolean postTranslate(float dx, float dy) {
        AffineTransform t = AffineTransform.getTranslateInstance(dx, dy);
        t.concatenate(transform);
        transform.setTransform(t);
        return true;
    }

    public void setScale(float sx, float sy) {
        transform.setToScale(sx, sy);
    }

    public void setScale(float sx, float sy, float px, float py) {
        transform.setToTranslation(px, py);
        transform.scale(sx, sy);
        transform.translate(-px, -py);
    }

    public boolean postScale(float sx, float sy) {
        AffineTransform t = AffineTransform.getScaleInstance(sx, sy);
        t.concatenate(transform);
        transform.setTransform(t);
        return true;
    }

    public void setRotate(float degrees) {
        transform.setToRotation(Math.toRadians(degrees));
    }

    public void setRotate(float degrees, float px, float py) {
        transform.setToRotation(Math.toRadians(degrees), px, py);
    }

    public boolean postRotate(float degrees) {
        AffineTransform t = AffineTransform.getRotateInstance(Math.toRadians(degrees));
        t.concatenate(transform);
        transform.setTransform(t);
        return true;
    }

    public boolean postRotate(float degrees, float px, float py) {
        AffineTransform t = AffineTransform.getRotateInstance(Math.toRadians(degrees), px, py);
        t.concatenate(transform);
        transform.setTransform(t);
        return true;
    }

    public boolean isIdentity() {
        return transform.isIdentity();
    }

    AffineTransform toAffineTransform() {
        return new AffineTransform(transform);
    }
}
