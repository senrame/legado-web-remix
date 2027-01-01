package android.graphics;

public class Paint {
    public static final int ANTI_ALIAS_FLAG = 0x01;
    public static final int FILTER_BITMAP_FLAG = 0x02;
    public static final int DITHER_FLAG = 0x04;

    private int flags;
    private int color = 0xFF000000;
    private int alpha = 255;

    public Paint() {
        this(0);
    }

    public Paint(int flags) {
        this.flags = flags;
    }

    public int getFlags() {
        return flags;
    }

    public void setFlags(int flags) {
        this.flags = flags;
    }

    public void setAntiAlias(boolean aa) {
        if (aa) flags |= ANTI_ALIAS_FLAG;
        else flags &= ~ANTI_ALIAS_FLAG;
    }

    public boolean isAntiAlias() {
        return (flags & ANTI_ALIAS_FLAG) != 0;
    }

    public void setFilterBitmap(boolean filter) {
        if (filter) flags |= FILTER_BITMAP_FLAG;
        else flags &= ~FILTER_BITMAP_FLAG;
    }

    public boolean isFilterBitmap() {
        return (flags & FILTER_BITMAP_FLAG) != 0;
    }

    public int getColor() {
        return color;
    }

    public void setColor(int color) {
        this.color = color;
        this.alpha = (color >>> 24) & 0xFF;
    }

    public int getAlpha() {
        return alpha;
    }

    public void setAlpha(int a) {
        this.alpha = Math.max(0, Math.min(255, a));
    }
}
