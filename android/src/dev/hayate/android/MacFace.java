package dev.hayate.android;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.View;

/**
 * A Mac as iDroMac's own character: the icon's display with two feelers and two eyes. The eyes are shut while the Mac is
 * off, open while it runs, and crossed when it cannot start; on a suspended one they are the sign for a pause, over the
 * last thing its screen showed.
 */
final class MacFace extends View {
    static final int OFF = 0, AWAKE = 1, PAUSED = 2, BROKEN = 3;

    /** Everything is measured in these: the drawing is 72 x 62. */
    private static final float W = 72, H = 62;

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final RectF screen = new RectF(5.2f, 12.2f, 66.8f, 46.8f);
    private final boolean small;
    /** A light body, on something dark. */
    boolean pale = Ui.dark;
    private Scene scene = Scene.HOME;
    private int state = OFF;
    /** The Mac's last picture, or null: the scene. */
    private Bitmap last;
    private BitmapShader shader;
    private float unit, left, top;
    /** 1 open, 0 shut. */
    private float lids = 1, look;
    private ValueAnimator blink;

    /** @param small in the dock: no shadow, bolder eyes */
    MacFace(Context c, boolean small) {
        super(c);
        this.small = small;
    }

    void show(Scene scene, int state, Bitmap last) {
        this.scene = scene;
        this.state = state;
        this.last = last;
        shader = null;
        rest();
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        unit = Math.min(w / W, h / H);
        left = (w - W * unit) / 2;
        top = (h - H * unit) / 2;
        shader = null;
    }

    private void makeShader() {
        int w = Math.max(1, Math.round(screen.width() * unit)), h = Math.max(1, Math.round(screen.height() * unit));
        Bitmap b = last != null ? last : scene.picture(w, h);
        shader = new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        float k = Math.max(screen.width() / b.getWidth(), screen.height() / b.getHeight()); // fills it, cut at two sides
        Matrix m = new Matrix();
        m.setScale(k, k);
        m.postTranslate(screen.centerX() - b.getWidth() * k / 2, screen.centerY() - b.getHeight() * k / 2);
        shader.setLocalMatrix(m);
    }

    @Override
    protected void onDraw(Canvas c) {
        if (unit <= 0) return;
        if (shader == null) makeShader();
        p.setColor(0xff000000); // a shader is drawn with its alpha, and the last drawing may have left it clear
        c.save();
        c.translate(left, top);
        c.scale(unit, unit);
        if (!small) {
            c.save();
            c.scale(1, 0.09f, 36, 59.6f);
            p.setShader(new RadialGradient(36, 59.6f, 27, 0x66000000, 0, Shader.TileMode.CLAMP));
            c.drawCircle(36, 59.6f, 27, p);
            c.restore();
        }
        p.setShader(new LinearGradient(0, 2, 0, 59, pale ? 0xfff4fbff : 0xff2b3f58, pale ? 0xffc3d3e2 : 0xff101d2d, Shader.TileMode.CLAMP));
        // Its feelers, neck and foot.
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(3.4f);
        float droop = state == AWAKE ? 0 : 1.6f;
        c.drawLine(20.5f, 11, 15.5f - droop, 2.6f + droop, p);
        c.drawLine(51.5f, 11, 56.5f + droop, 2.6f + droop, p);
        p.setStyle(Paint.Style.FILL);
        Path neck = new Path();
        neck.moveTo(30.4f, 49);
        neck.lineTo(41.6f, 49);
        neck.lineTo(43.6f, 57);
        neck.lineTo(28.4f, 57);
        neck.close();
        c.drawPath(neck, p);
        c.drawRoundRect(23, 55.6f, 49, 59.6f, 2, 2, p);
        c.drawRoundRect(2, 9, 70, 50, 7.4f, 7.4f, p);

        p.setShader(shader);
        c.drawRoundRect(screen, 4.4f, 4.4f, p);
        p.setShader(null);
        boolean picture = last != null;
        p.setColor(state == AWAKE ? picture ? 0 : 0x14000000 : 0x4d060c16);
        c.drawRoundRect(screen, 4.4f, 4.4f, p);
        if (!small) { // light on the glass
            p.setShader(new LinearGradient(5, 12, 40, 47, new int[] {0x30ffffff, 0x0cffffff, 0}, new float[] {0, 0.42f, 0.43f}, Shader.TileMode.CLAMP));
            c.drawRoundRect(screen, 4.4f, 4.4f, p);
            p.setShader(null);
        }
        if (!(picture && state == AWAKE)) eyes(c);
        c.restore();
    }

    private void eyes(Canvas c) {
        float half = small ? 4.2f : 3.3f, high = small ? 7.6f : 6.8f, y = 29.5f;
        for (int side = -1; side <= 1; side += 2) {
            if (state == PAUSED) { // close together: the sign for a pause
                float k = small ? 1 : 0.72f, x = 36 + side * 5.2f * k;
                if (side < 0 && !small) {
                    p.setColor(0x8c0b1622);
                    c.drawCircle(36, y, 10.6f, p);
                }
                p.setColor(0xffffffff);
                c.drawRoundRect(x - 2.7f * k, y - high * 0.85f * k, x + 2.7f * k, y + high * 0.85f * k, 2.7f * k, 2.7f * k, p);
                continue;
            }
            float x = 36 + side * 11 + look;
            p.setColor(state == BROKEN ? 0xffffc48a : 0xffffffff);
            if (state == OFF || state == BROKEN) {
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(small ? 3.4f : 2.5f);
                if (state == OFF) c.drawArc(x - 5, y - 5.4f, x + 5, y + 4, 20, 140, false, p); // asleep
                else {
                    c.drawLine(x - 3.6f, y - 3.6f, x + 3.6f, y + 3.6f, p);
                    c.drawLine(x - 3.6f, y + 3.6f, x + 3.6f, y - 3.6f, p);
                }
                p.setStyle(Paint.Style.FILL);
                continue;
            }
            float h = Math.max(1.1f, high * lids);
            if (state == AWAKE && !small) {
                p.setColor(Scene.alpha(scene.accent, 0.30f));
                c.drawRoundRect(x - half - 1.6f, y - h - 1.6f, x + half + 1.6f, y + h + 1.6f, half + 1.6f, half + 1.6f, p);
                p.setColor(0xffffffff);
            }
            c.drawRoundRect(x - half, y - h, x + half, y + h, half, half, p);
        }
    }

    // ---- Alive: a blink now and then, a look aside. Nothing moves in between, so it costs next to nothing. ----

    private final Runnable next = this::live;
    private boolean living;

    /** From the screen's onResume to its onPause. */
    void live(boolean on) {
        living = on;
        rest();
    }

    private void rest() {
        removeCallbacks(next);
        if (blink != null) blink.cancel();
        blink = null;
        lids = 1;
        look = 0;
        if (living && !small && state == AWAKE && ValueAnimator.areAnimatorsEnabled()) postDelayed(next, 2600);
    }

    private void live() {
        if (!isAttachedToWindow()) return;
        double chance = Math.random();
        float to = chance < 0.3 ? -3.4f : chance < 0.6 ? 3.4f : 0, from = look;
        blink = ValueAnimator.ofFloat(0, 1);
        blink.setDuration(190);
        blink.addUpdateListener(a -> {
            float t = a.getAnimatedFraction();
            lids = Math.abs(1 - 2 * t);
            look = t < 0.5f ? from : to; // it looks elsewhere behind its lids
            invalidate();
        });
        blink.start();
        postDelayed(next, 1800 + (long) (Math.random() * 3600));
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        removeCallbacks(next);
        if (blink != null) blink.cancel();
    }
}
