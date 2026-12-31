package dev.hayate.android;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;

/**
 * A macOS version's own scene: its colours on the launcher, and the picture on its Mac's screen. Drawn here, in code,
 * for iDroMac; none of it is Apple's artwork.
 */
enum Scene {
    /** No version: the app icon's own colours. */
    HOME(0xff12305a, 0xff1b7fd6, 0xff35d29a, 0xff7cf5c4),
    SUNRISE(0xff24185f, 0xffb03a83, 0xffff8f5e, 0xffffa884),
    LAKE(0xff0a3f63, 0xff1c93ad, 0xff9fead9, 0xff74e6d6),
    FOREST(0xff0c3327, 0xff2b8054, 0xffcdea80, 0xffb4ea78),
    HILLS(0xff2f63a8, 0xfff0b765, 0xff4c7d36, 0xffffcc6e),
    PETALS(0xff1a2a70, 0xffe2502c, 0xffffb74d, 0xffff9d63),
    WAVES(0xff311a6b, 0xff9a3bbb, 0xffff82b4, 0xffe0a3ff);

    /** From the top of the picture to its foot, and the one for what can be pressed (always light: dark words on it). */
    final int high, middle, low, accent;
    /** What is written on the accent. */
    static final int ON_ACCENT = 0xff0b1622;

    Scene(int high, int middle, int low, int accent) {
        this.high = high;
        this.middle = middle;
        this.low = low;
        this.accent = accent;
    }

    static Scene of(int major) {
        switch (major) {
            case 27: return SUNRISE;
            case 26: return LAKE;
            case 15: return FOREST;
            case 14: return HILLS;
            case 13: return PETALS;
            case 12: return WAVES;
            default: return HOME;
        }
    }

    static int mix(int a, int b, float t) {
        int c = 0;
        for (int s = 0; s < 32; s += 8) {
            int x = a >>> s & 0xff, y = b >>> s & 0xff;
            c |= Math.round(x + (y - x) * t) << s;
        }
        return c;
    }

    static int alpha(int color, float a) {
        return color & 0xffffff | Math.round(255 * a) << 24;
    }

    Bitmap picture(int w, int h) {
        Bitmap b = Bitmap.createBitmap(Math.max(1, w), Math.max(1, h), Bitmap.Config.ARGB_8888);
        paint(new Canvas(b), b.getWidth(), b.getHeight());
        return b;
    }

    private void paint(Canvas c, float w, float h) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
        p.setShader(new LinearGradient(0, 0, w * 0.25f, h, new int[] {high, mix(high, middle, 0.75f), middle}, null, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        p.setShader(null);
        switch (this) {
            case SUNRISE:
                for (int i = 0; i < 7; i++) {
                    p.setColor(alpha(mix(middle, low, i / 6f), 0.34f + i * 0.09f));
                    c.drawCircle(w * 0.62f, h * 1.08f, h * (1.12f - i * 0.145f), p);
                }
                break;
            case LAKE:
                ridge(c, p, w, h, 0.50f, 0.17f, 1.3f, 0.4f, mix(high, middle, 0.75f), 0.62f);
                ridge(c, p, w, h, 0.55f, 0.12f, 2.1f, 2.2f, mix(high, middle, 0.35f), 0.62f);
                p.setShader(new LinearGradient(0, h * 0.62f, 0, h, middle, low, Shader.TileMode.CLAMP));
                c.drawRect(0, h * 0.62f, w, h, p);
                p.setShader(null);
                for (int i = 0; i < 9; i++) {
                    float y = h * (0.65f + i * 0.042f), half = w * (0.08f + 0.035f * i), x = w * (0.56f + 0.05f * (float) Math.sin(i * 2.4));
                    p.setColor(alpha(0xffffffff, 0.34f - i * 0.022f));
                    c.drawRoundRect(x - half, y, x + half, y + h * 0.011f, h, h, p);
                }
                break;
            case FOREST:
                p.setShader(new RadialGradient(w * 0.66f, h * 0.1f, h * 1.1f, alpha(low, 0.95f), alpha(low, 0), Shader.TileMode.CLAMP));
                c.drawRect(0, 0, w, h, p);
                p.setShader(null);
                float[] at = {0.05f, 0.15f, 0.29f, 0.40f, 0.55f, 0.74f, 0.86f, 0.97f}, wide = {0.055f, 0.03f, 0.07f, 0.026f, 0.034f, 0.08f, 0.03f, 0.06f};
                for (int i = 0; i < at.length; i++) {
                    float x = w * at[i], half = w * wide[i] / 2;
                    p.setColor(alpha(mix(high, middle, wide[i] > 0.05f ? 0.05f : 0.5f), wide[i] > 0.05f ? 0.96f : 0.75f));
                    Path t = new Path();
                    t.moveTo(x - half * 0.8f, 0);
                    t.lineTo(x + half * 0.8f, 0);
                    t.quadTo(x + half, h * 0.8f, x + half * 1.7f, h);
                    t.lineTo(x - half * 1.7f, h);
                    t.quadTo(x - half, h * 0.8f, x - half * 0.8f, 0);
                    c.drawPath(t, p);
                }
                ridge(c, p, w, h, 0.93f, 0.05f, 2.6f, 0.7f, mix(high, 0xff000000, 0.25f), 1);
                break;
            case HILLS:
                p.setColor(0xfffff0c2);
                c.drawCircle(w * 0.7f, h * 0.34f, h * 0.11f, p);
                ridge(c, p, w, h, 0.56f, 0.07f, 1.5f, 1.1f, mix(middle, low, 0.35f), 1);
                ridge(c, p, w, h, 0.68f, 0.09f, 1.1f, 3.0f, mix(middle, low, 0.7f), 1);
                ridge(c, p, w, h, 0.84f, 0.10f, 0.9f, 5.2f, mix(low, 0xff16320f, 0.3f), 1);
                break;
            case PETALS:
                for (int i = 0; i < 13; i++) {
                    c.save();
                    c.rotate(-84 + i * 14, w * 0.5f, h * 1.12f);
                    p.setColor(alpha(mix(middle, low, Math.abs(i - 6) / 6f), 0.62f));
                    c.drawOval(w * 0.5f - h * 0.13f, h * 0.10f, w * 0.5f + h * 0.13f, h * 1.12f, p);
                    c.restore();
                }
                break;
            case WAVES:
                for (int i = 0; i < 6; i++) ridge(c, p, w, h, 0.32f + i * 0.13f, 0.11f - i * 0.008f, 0.9f + i * 0.08f, i * 0.75f, mix(mix(high, middle, 0.6f), low, i / 5f), 1);
                break;
            default:
                p.setShader(new RadialGradient(w * 0.85f, h * 1.05f, h * 1.25f, alpha(low, 0.95f), alpha(low, 0), Shader.TileMode.CLAMP));
                c.drawRect(0, 0, w, h, p);
                p.setShader(null);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(h * 0.012f);
                for (int i = 0; i < 6; i++) {
                    p.setColor(alpha(0xffffffff, 0.20f - i * 0.028f));
                    c.drawCircle(w * 0.85f, h * 1.05f, h * (0.35f + i * 0.17f), p);
                }
        }
    }

    /** A soft line of hills, waves or mountains, filled down to `to` of the height. */
    private static void ridge(Canvas c, Paint p, float w, float h, float at, float rise, float turns, float phase, int color, float to) {
        Path r = new Path();
        r.moveTo(0, h * to);
        for (int i = 0; i <= 48; i++) {
            double x = i / 48.0 * Math.PI * 2 * turns + phase;
            r.lineTo(w * i / 48f, h * (at - rise * (float) (0.7 * Math.sin(x) + 0.3 * Math.sin(x * 2.3 + phase))));
        }
        r.lineTo(w, h * to);
        r.close();
        p.setColor(color);
        c.drawPath(r, p);
    }
}
