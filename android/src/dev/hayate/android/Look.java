package dev.hayate.android;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;

/** A theme: the colours of every screen (Ui's roles, explained there), and the two lights behind a page. */
enum Look {
    NIGHT(1, R.string.about_theme_dark, true, 0xff08111d, 0xff121d2c, 0xff1e2b3d, 0xff1f2c3e, 0xffeaf2fa, 0xffb4c2d3, 0xff8797ab,
        0xff7cf5c4, 0xff00382a, 0xff1b4a4c, 0xffc9fbe6, 0xff7f90a5, 0xff1b7fd6, 0xff35d29a),
    DAY(2, R.string.about_theme_light, false, 0xffeaf3f6, 0xffffffff, 0xffdfeaee, 0xffdde7eb, 0xff0c1826, 0xff3e4d5e, 0xff5f6e7f,
        0xff006c52, 0xffffffff, 0xffc4efdf, 0xff00382a, 0xff6d7c8c, 0xff4db4f0, 0xff58d9ab),
    /** Pixels that show black are off on an OLED screen. */
    BLACK(3, R.string.theme_black, true, 0xff000000, 0xff101215, 0xff1f2328, 0xff1d2126, 0xfff4f6f8, 0xffb8bfc8, 0xff8a929c,
        0xffb4d3ff, 0xff002f5c, 0xff223a57, 0xffd9e8ff, 0xff7d858f, 0xff000000, 0xff000000),
    OCEAN(4, R.string.theme_ocean, true, 0xff04161f, 0xff0b2531, 0xff163746, 0xff153441, 0xffe4f6fb, 0xffa9c9d5, 0xff7d9fad,
        0xff5fe0ff, 0xff003543, 0xff104b5c, 0xffc6f3ff, 0xff749aa8, 0xff0a9cc0, 0xff2c5be0),
    FOREST(5, R.string.theme_forest, true, 0xff0b1410, 0xff14211a, 0xff203127, 0xff1f2e25, 0xffeaf5ec, 0xffb3c6b8, 0xff869b8c,
        0xffb4ea78, 0xff1c3700, 0xff31491f, 0xffdcf9b8, 0xff7f9484, 0xff2b8054, 0xff9cc53a),
    DUSK(6, R.string.theme_dusk, true, 0xff170f1d, 0xff241929, 0xff36273d, 0xff322438, 0xfff8edf8, 0xffcdb9cf, 0xffa18ca4,
        0xffffab8a, 0xff4e1600, 0xff5c2f3c, 0xffffdcd2, 0xff9a859d, 0xffb03a83, 0xffff8f5e),
    PAPER(7, R.string.theme_paper, false, 0xfff5eee1, 0xfffffbf3, 0xffece2cf, 0xffe9dfcd, 0xff261d10, 0xff55493a, 0xff6f604d,
        0xff96431b, 0xffffffff, 0xfff7d9c4, 0xff431700, 0xff83745f, 0xfff2b45e, 0xffe58a5a),
    BLOSSOM(8, R.string.theme_blossom, false, 0xfffbeef3, 0xfffffcfd, 0xfff5dfe7, 0xfff3dde5, 0xff29121c, 0xff5d424d, 0xff775a66,
        0xffa62a62, 0xffffffff, 0xffffd7e5, 0xff46001f, 0xff8c6f7b, 0xffff8fba, 0xffbd93f2);

    /** What is saved ("theme"); SYSTEM is NIGHT or DAY, as Android's dark mode is. */
    static final int SYSTEM = 0;

    final int id, name;
    final boolean dark;
    final int page, surface, control, hairline, text, dim, faint, primary, onPrimary, selected, onSelected, outline, light, second;

    Look(int id, int name, boolean dark, int page, int surface, int control, int hairline, int text, int dim, int faint,
         int primary, int onPrimary, int selected, int onSelected, int outline, int light, int second) {
        this.id = id;
        this.name = name;
        this.dark = dark;
        this.page = page;
        this.surface = surface;
        this.control = control;
        this.hairline = hairline;
        this.text = text;
        this.dim = dim;
        this.faint = faint;
        this.primary = primary;
        this.onPrimary = onPrimary;
        this.selected = selected;
        this.onSelected = onSelected;
        this.outline = outline;
        this.light = light;
        this.second = second;
    }

    /** What the user chose: an id, or SYSTEM. Read in the Macs' process too, so reloaded each time (as AppSettings). */
    @SuppressWarnings("deprecation")
    static int choice(Context c) {
        return c.getSharedPreferences("app", Context.MODE_MULTI_PROCESS).getInt("theme", SYSTEM);
    }

    static void choose(Context c, int id) {
        c.getSharedPreferences("app", Context.MODE_PRIVATE).edit().putInt("theme", id).apply();
    }

    static Look now(Context c) {
        int id = choice(c);
        for (Look l : values()) if (l.id == id) return l;
        return (c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_NO ? DAY : NIGHT;
    }

    /** Over a Mac's screen, which is dark until macOS draws: the chosen theme when it is a dark one. */
    static Look overMac(Context c) {
        Look l = now(c);
        return l.dark ? l : NIGHT;
    }

    /** The page with its two lights, from the top corners. */
    void paint(Canvas c, Paint p, float l, float t, float r, float b) {
        p.setShader(null);
        p.setColor(page);
        c.drawRect(l, t, r, b, p);
        if (light == page) return;
        float far = Math.max(r - l, b - t);
        glow(c, p, l, t, r, b, l + (r - l) * 0.12f, t - far * 0.06f, far * 0.55f, light, dark ? 0.42f : 0.40f);
        glow(c, p, l, t, r, b, r, t + far * 0.04f, far * 0.42f, second, dark ? 0.26f : 0.34f);
    }

    private static void glow(Canvas c, Paint p, float l, float t, float r, float b, float x, float y, float far, int color, float a) {
        p.setColor(0xff000000);
        p.setShader(new RadialGradient(x, y, Math.max(1, far), new int[] {Scene.alpha(color, a), Scene.alpha(color, a * 0.4f), Scene.alpha(color, 0)},
            new float[] {0, 0.45f, 1}, Shader.TileMode.CLAMP));
        c.drawRect(l, t, r, b, p);
        p.setShader(null);
    }

    Drawable backdrop() {
        return new Drawable() {
            private final Paint p = new Paint(Paint.DITHER_FLAG);

            @Override
            public void draw(Canvas c) {
                Rect b = getBounds();
                paint(c, p, b.left, b.top, b.right, b.bottom);
            }

            @Override
            public void setAlpha(int a) {}

            @Override
            public void setColorFilter(ColorFilter f) {}

            @Override
            public int getOpacity() {
                return PixelFormat.OPAQUE;
            }
        };
    }
}
