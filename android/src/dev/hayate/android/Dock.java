package dev.hayate.android;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.LinearLayout;

/**
 * The launcher's dock: a pane of glass in the light of the Mac on the stage. What is under the finger (or the mouse) grows
 * and pushes its neighbours aside; slide along and let go to open. The Mac on the stage stands out of it. Each item is a
 * column whose first child is its picture.
 */
final class Dock extends LinearLayout {
    /** How much larger the one under the finger gets, how much the one on the stage is, and how far the growing reaches (dp). */
    private static final float GROW = 0.42f, STANDS = 0.36f, REACH = 78;

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
    private final int slop;
    private final float radius;
    /** Room over the glass, for what stands out of it. */
    private int head;
    private int accent = Scene.HOME.accent;
    private View chosen, under;
    /** Where the finger is, and how much it counts: 0 when there is none, 1 when there is. */
    private float at, near, downX;
    /** The chosen one's rise: 0 to 1, a little over on its way. */
    private float risen = 1;
    private boolean sliding;
    private ValueAnimator nearing, rising;
    /** The glass, a little wider while its items are apart. */
    private float left, right;

    Dock(Context c) {
        super(c);
        slop = ViewConfiguration.get(c).getScaledTouchSlop();
        radius = Ui.dp(c, 30);
        setGravity(Gravity.TOP);
        setClipChildren(false);
        setClipToPadding(false);
        setWillNotDraw(false);
    }

    /** New items are in: the one on the stage, its colour, whether it has just been chosen. */
    void light(View chosen, int accent, int head, boolean rise) {
        this.chosen = chosen;
        this.accent = accent;
        this.head = head;
        under = null;
        sliding = false;
        near = 0;
        risen = 1;
        if (nearing != null) nearing.cancel();
        if (rising != null) rising.cancel();
        if (rise && ValueAnimator.areAnimatorsEnabled()) {
            risen = 0;
            rising = ValueAnimator.ofFloat(0, 1);
            rising.setDuration(380);
            rising.setInterpolator(new OvershootInterpolator(2.4f));
            rising.addUpdateListener(a -> {
                risen = (float) a.getAnimatedValue();
                place();
            });
            rising.start();
        }
        place();
    }

    private boolean item(View v) {
        return v.hasOnClickListeners();
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        place();
    }

    /** Sizes and places by the finger; only drawn so, their layout stays. */
    private void place() {
        int n = getChildCount();
        float reach = Ui.dp(getContext(), REACH), before = 0, atFinger = 0, total = 0;
        float[] wider = new float[n], size = new float[n];
        for (int i = 0; i < n; i++) {
            View v = getChildAt(i);
            size[i] = 1;
            if (!item(v) || v.getWidth() == 0) continue;
            float d = (v.getLeft() + v.getWidth() / 2f - at) / reach;
            size[i] = (1 + GROW * near * (float) Math.exp(-d * d)) * (v == chosen ? 1 + STANDS * risen * (1 - near * 0.6f) : 1);
            wider[i] = (size[i] - 1) * ((LinearLayout) v).getChildAt(0).getWidth() * 0.8f * near;
            total += wider[i];
            float part = Math.max(0, Math.min(1, (at - v.getLeft()) / v.getWidth()));
            atFinger += wider[i] * part;
        }
        for (int i = 0; i < n; i++) {
            View v = getChildAt(i);
            v.setTranslationX(before + wider[i] / 2 - atFinger);
            before += wider[i];
            if (!item(v)) continue;
            View picture = ((LinearLayout) v).getChildAt(0);
            picture.setPivotX(picture.getWidth() / 2f);
            picture.setPivotY(picture.getHeight());
            picture.setScaleX(size[i]);
            picture.setScaleY(size[i]);
        }
        left = -atFinger;
        right = total - atFinger;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        float l = left, r = getWidth() + right, t = head, b = getHeight(), line = Math.max(1, Ui.px(1));
        if (b <= t) return;
        // The glass: the page's colour, warmed by the scene, lighter at its upper edge.
        int base = Ui.dark ? Scene.mix(Ui.PAGE, Ui.SURFACE, 0.8f) : Ui.SURFACE, warm = Scene.mix(base, accent, Ui.dark ? 0.16f : 0.22f);
        p.setShader(new LinearGradient(l, t, r, b, Scene.alpha(warm, Ui.dark ? 0.78f : 0.82f), Scene.alpha(base, Ui.dark ? 0.70f : 0.72f), Shader.TileMode.CLAMP));
        c.drawRoundRect(l, t, r, b, radius, radius, p);
        if (chosen != null && chosen.getWidth() > 0) { // the light under the one on the stage
            float x = chosen.getLeft() + chosen.getWidth() / 2f + chosen.getTranslationX(), y = t + (b - t) * 0.42f, far = chosen.getWidth() * 0.95f;
            c.save();
            c.clipRect(l, t, r, b);
            p.setShader(new RadialGradient(x, y, far, Scene.alpha(accent, (Ui.dark ? 0.50f : 0.75f) * Math.min(1, risen)), Scene.alpha(accent, 0), Shader.TileMode.CLAMP));
            c.drawRoundRect(l, t, r, b, radius, radius, p);
            c.restore();
        }
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(line);
        p.setShader(new LinearGradient(0, t, 0, b, Scene.alpha(0xffffffff, Ui.dark ? 0.42f : 1), Scene.alpha(Ui.dark ? 0xffffffff : 0xff0c1826, 0.08f), Shader.TileMode.CLAMP));
        c.drawRoundRect(l + line / 2, t + line / 2, r - line / 2, b - line / 2, radius, radius, p);
        p.setStyle(Paint.Style.FILL);
        p.setShader(null);
    }

    // ---- The finger, the mouse ----

    /** On a narrow screen the dock itself is slid from side to side. */
    private boolean slides() {
        View shelf = (View) getParent().getParent();
        return !shelf.canScrollHorizontally(1) && !shelf.canScrollHorizontally(-1);
    }

    private void near(boolean on) {
        if (nearing != null) nearing.cancel();
        if (!ValueAnimator.areAnimatorsEnabled()) {
            near = on ? 1 : 0;
            place();
            return;
        }
        nearing = ValueAnimator.ofFloat(near, on ? 1 : 0);
        nearing.setDuration(on ? 130 : 220);
        nearing.setInterpolator(new DecelerateInterpolator());
        nearing.addUpdateListener(a -> {
            near = (float) a.getAnimatedValue();
            place();
        });
        nearing.start();
    }

    private void follow(float x, boolean tick) {
        at = x;
        View now = null;
        for (int i = 0; i < getChildCount(); i++) {
            View v = getChildAt(i);
            if (item(v) && x >= v.getLeft() && x < v.getRight()) now = v;
        }
        if (now != under && now != null && tick) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        under = now;
        place();
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent e) {
        if (!slides()) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                getParent().requestDisallowInterceptTouchEvent(true); // the shelf takes every slide else, also with nothing to scroll
                downX = e.getX();
                sliding = false;
                follow(downX, false);
                near(true);
                break;
            case MotionEvent.ACTION_MOVE:
                if (Math.abs(e.getX() - downX) > slop) sliding = true;
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                near(false);
                break;
            default:
                break;
        }
        return sliding;
    }

    @Override
    @SuppressWarnings("ClickableViewAccessibility") // each item is a button of its own
    public boolean onTouchEvent(MotionEvent e) {
        if (!slides()) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: // between two items: onInterceptTouchEvent has seen it
                return true;
            case MotionEvent.ACTION_MOVE:
                if (Math.abs(e.getX() - downX) > slop) sliding = true;
                if (sliding) follow(e.getX(), true);
                return true;
            case MotionEvent.ACTION_UP:
                near(false);
                // Let go away from the dock: nothing was meant.
                View v = under;
                boolean on = e.getY() > -Ui.dp(getContext(), 40) && e.getY() < getHeight() + Ui.dp(getContext(), 24);
                if (sliding && on && v != null) v.performClick();
                sliding = false;
                return true;
            case MotionEvent.ACTION_CANCEL:
                near(false);
                sliding = false;
                return true;
            default:
                return true;
        }
    }

    @Override
    protected boolean dispatchHoverEvent(MotionEvent e) {
        if (e.isFromSource(android.view.InputDevice.SOURCE_MOUSE) && slides()) {
            int act = e.getActionMasked();
            if (act == MotionEvent.ACTION_HOVER_ENTER) near(true);
            if (act == MotionEvent.ACTION_HOVER_EXIT) near(false);
            else follow(e.getX(), false);
        }
        return super.dispatchHoverEvent(e);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (nearing != null) nearing.cancel();
        if (rising != null) rising.cancel();
    }
}
