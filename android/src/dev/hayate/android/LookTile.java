package dev.hayate.android;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;

/** A theme to choose: the launcher, small, in its colours, over its name. */
final class LookTile extends View {
    private final Look look, other;
    private final String name;
    private final boolean chosen;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final Path shape = new Path(), half = new Path();

    /** @param other for the choice that follows Android: the theme in its other half; else null */
    LookTile(Context c, Look look, Look other, String name, boolean chosen) {
        super(c);
        this.look = look;
        this.other = other;
        this.name = name;
        this.chosen = chosen;
        setContentDescription(name);
        setSelected(chosen);
        setForeground(Ui.rippleRound(0, Ui.RIPPLE, 18));
    }

    @Override
    protected void onMeasure(int ws, int hs) {
        int w = MeasureSpec.getSize(ws);
        setMeasuredDimension(w, Math.round((w - Ui.px(8)) * 0.62f + Ui.px(8) + Ui.px(20) + textSize() * 1.2f));
    }

    private float textSize() {
        return 13 * getResources().getDisplayMetrics().scaledDensity;
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo n) {
        super.onInitializeAccessibilityNodeInfo(n);
        n.setClassName("android.widget.RadioButton");
        n.setCheckable(true);
        n.setChecked(chosen);
    }

    @Override
    protected void onDraw(Canvas c) {
        float in = Ui.px(4), w = getWidth() - in * 2, h = w * 0.62f, r = Ui.px(14);
        if (w <= 0) return;
        c.save();
        c.translate(in, in);
        shape.reset();
        shape.addRoundRect(0, 0, w, h, r, r, Path.Direction.CW);
        c.save();
        c.clipPath(shape);
        launcher(c, look, w, h);
        if (other != null) {
            half.reset();
            half.moveTo(w * 0.62f, 0);
            half.lineTo(w, 0);
            half.lineTo(w, h);
            half.lineTo(w * 0.38f, h);
            half.close();
            c.clipPath(half);
            launcher(c, other, w, h);
        }
        c.restore();
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(Ui.px(1));
        p.setColor(Scene.alpha(Ui.TEXT, 0.16f));
        c.drawPath(shape, p);
        if (chosen) {
            p.setStrokeWidth(Ui.px(3));
            p.setColor(Ui.PRIMARY);
            float o = Ui.px(2.5f);
            c.drawRoundRect(-o, -o, w + o, h + o, r + o, r + o, p);
        }
        p.setStyle(Paint.Style.FILL);
        if (chosen) { // the tick, so that the ring's colour does not say it alone
            float x = w - Ui.px(15), y = Ui.px(15), k = Ui.px(1);
            p.setColor(Ui.PRIMARY);
            c.drawCircle(x, y, Ui.px(10), p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeWidth(Ui.px(2));
            p.setColor(Ui.ON_PRIMARY);
            c.drawLine(x - 4 * k, y + 0.5f * k, x - 1.2f * k, y + 3.4f * k, p);
            c.drawLine(x - 1.2f * k, y + 3.4f * k, x + 4.4f * k, y - 3 * k, p);
            p.setStyle(Paint.Style.FILL);
        }
        c.restore();
        p.setColor(chosen ? Ui.TEXT : Ui.DIM);
        p.setTypeface(Ui.medium());
        p.setTextSize(textSize());
        float wide = p.measureText(name);
        if (wide > w) p.setTextSize(textSize() * w / wide);
        p.setTextAlign(Paint.Align.CENTER);
        c.drawText(name, getWidth() / 2f, in + h + Ui.px(8) - p.ascent(), p);
    }

    /** The home screen in a few strokes: words and a button, the Mac, the dock. */
    private void launcher(Canvas c, Look l, float w, float h) {
        l.paint(c, p, 0, 0, w, h);
        float u = w / 100;
        p.setColor(l.text);
        c.drawRoundRect(9 * u, 15 * u, 36 * u, 20 * u, 3 * u, 3 * u, p);
        p.setColor(l.dim);
        c.drawRoundRect(9 * u, 23.5f * u, 28 * u, 26 * u, 2 * u, 2 * u, p);
        p.setColor(l.primary);
        c.drawRoundRect(9 * u, 31 * u, 30 * u, 38.5f * u, 4 * u, 4 * u, p);

        // The Mac.
        p.setColor(l.dark ? 0xffdce7f0 : 0xff1c2d42);
        c.drawRoundRect(64 * u, 36 * u, 70 * u, 41 * u, u, u, p);
        c.drawRoundRect(48 * u, 11 * u, 86 * u, 37 * u, 4 * u, 4 * u, p);
        p.setShader(new LinearGradient(50 * u, 13 * u, 84 * u, 35 * u, Scene.mix(l.light, 0xff101828, 0.35f), Scene.mix(l.second, l.primary, 0.35f), Shader.TileMode.CLAMP));
        c.drawRoundRect(50 * u, 13 * u, 84 * u, 35 * u, 2.6f * u, 2.6f * u, p);
        p.setShader(null);
        p.setColor(0xffffffff);
        for (int s = -1; s <= 1; s += 2) c.drawRoundRect((67 + s * 6 - 1.6f) * u, 20 * u, (67 + s * 6 + 1.6f) * u, 27.5f * u, 1.6f * u, 1.6f * u, p);

        // The dock.
        p.setColor(l.surface);
        c.drawRoundRect(27 * u, 47 * u, 73 * u, 58 * u, 4.4f * u, 4.4f * u, p);
        int[] dots = {l.primary, l.selected, l.control, l.control};
        for (int i = 0; i < dots.length; i++) {
            p.setColor(dots[i]);
            c.drawRoundRect((31 + i * 10.3f) * u, 49.2f * u, (38 + i * 10.3f) * u, 55.8f * u, 2 * u, 2 * u, p);
        }
    }
}
