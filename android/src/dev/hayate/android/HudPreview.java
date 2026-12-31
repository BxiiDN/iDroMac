package dev.hayate.android;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;

/** A small Mac's screen with the performance overlay as it is set now, with made-up numbers. A corner pressed is where it goes. */
final class HudPreview extends View {
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Path shape = new Path();
    private final RectF box = new RectF();
    private final Ui.IntSink corner;
    private Bitmap scene;

    HudPreview(Context c, Ui.IntSink corner) {
        super(c);
        this.corner = corner;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO); // the position has its own choice under it
    }

    @Override
    protected void onMeasure(int ws, int hs) {
        int w = MeasureSpec.getSize(ws);
        setMeasuredDimension(w, Math.min(Math.round(w * 0.46f), Ui.dp(getContext(), 230)));
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        scene = w > 0 && h > 0 ? Scene.SUNRISE.picture(w, h) : null;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (!isEnabled()) return false;
        if (e.getActionMasked() == MotionEvent.ACTION_UP) {
            corner.take((e.getY() < getHeight() / 2f ? 0 : 2) + (e.getX() < getWidth() / 2f ? 0 : 1)); // AppSettings.HUD_TOP_LEFT and on
            playSoundEffect(android.view.SoundEffectConstants.CLICK);
        }
        return true;
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight(), d = Ui.px(1);
        if (scene == null) return;
        c.save();
        shape.reset();
        shape.addRoundRect(0, 0, w, h, 14 * d, 14 * d, Path.Direction.CW);
        c.clipPath(shape);
        c.drawBitmap(scene, 0, 0, p);
        // macOS: its menu bar, a window, the Dock.
        p.setColor(0x47ffffff);
        c.drawRect(0, 0, w, 9 * d, p);
        c.drawRoundRect(w * 0.34f, h - 21 * d, w * 0.66f, h - 6 * d, 5 * d, 5 * d, p);
        p.setColor(0xf2f7f8fb);
        c.drawRoundRect(w * 0.32f, h * 0.22f, w * 0.70f, h * 0.76f, 6 * d, 6 * d, p);
        int[] lights = {0xffff5f57, 0xfffebc2e, 0xff28c840};
        for (int i = 0; i < 3; i++) {
            p.setColor(lights[i]);
            c.drawCircle(w * 0.32f + (9 + i * 8) * d, h * 0.22f + 9 * d, 2.6f * d, p);
        }
        p.setColor(0x330c1826);
        for (int i = 0; i < 4; i++) c.drawRoundRect(w * 0.35f, h * 0.22f + (22 + i * 11) * d, w * (0.64f - 0.05f * (i % 3)), h * 0.22f + (26 + i * 11) * d, 2 * d, 2 * d, p);

        if (AppSettings.hud(getContext())) overlay(c, w, h, d);
        c.restore();
    }

    private void overlay(Canvas c, float w, float h, float d) {
        int items = AppSettings.hudItems(getContext()), opacity = AppSettings.hudOpacity(getContext()), place = AppSettings.hudPlace(getContext());
        String[][] all = {{"FPS", "60"}, {"CPU", "182%"}, {"MEM", "3.1 GB"}, {"GPU", "47%"}, {"TEMP", "38°"}};
        int[] bits = {AppSettings.HUD_FPS, AppSettings.HUD_CPU, AppSettings.HUD_MEM, AppSettings.HUD_GPU, AppSettings.HUD_TEMP};
        int n = 0;
        for (int b : bits) if ((items & b) != 0) n++;
        boolean graph = (items & AppSettings.HUD_GRAPH) != 0;
        if (n == 0 && !graph) return;
        float line = 13 * d, wide = 92 * d, high = n * line + (graph ? 22 * d : 0) + 9 * d, m = 8 * d;
        float x = (place & 1) == 0 ? m : w - m - wide, y = (place & 2) == 0 ? m + 8 * d : h - m - high;
        box.set(x, y, x + wide, y + high);
        p.setColor(Math.round(opacity * 2.55f) << 24 | 0x101014);
        c.drawRoundRect(box, 6 * d, 6 * d, p);
        p.setTextSize(9.5f * d);
        p.setShadowLayer(opacity < 60 ? 2 * d : 0, 0, 0, 0xff000000);
        float at = y + 4 * d;
        for (int i = 0; i < bits.length; i++) {
            if ((items & bits[i]) == 0) continue;
            at += line;
            p.setTypeface(Typeface.MONOSPACE);
            p.setTextAlign(Paint.Align.LEFT);
            p.setColor(0xffd5d9e0);
            c.drawText(all[i][0], x + 7 * d, at - 3 * d, p);
            p.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
            p.setTextAlign(Paint.Align.RIGHT);
            p.setColor(0xffffffff);
            c.drawText(all[i][1], x + wide - 7 * d, at - 3 * d, p);
        }
        p.clearShadowLayer();
        if (!graph) return;
        shape.reset();
        for (int i = 0; i <= 24; i++) {
            float gx = x + 7 * d + (wide - 14 * d) * i / 24, gy = at + 13 * d - (float) (Math.sin(i * 0.9) * 0.5 + Math.sin(i * 0.37 + 1) * 0.5) * 6 * d;
            if (i == 0) shape.moveTo(gx, gy);
            else shape.lineTo(gx, gy);
        }
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.5f * d);
        p.setColor(0xff7cf5c4);
        c.drawPath(shape, p);
        p.setStyle(Paint.Style.FILL);
    }
}
