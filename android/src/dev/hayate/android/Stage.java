package dev.hayate.android;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;

import java.util.function.IntConsumer;

/** The launcher's middle, where one Mac stands at a time: a swipe to either side brings the next. */
final class Stage extends FrameLayout {
    private final Backdrop backdrop;
    private final int slop;
    /** Hears +1 or -1, only when there is a Mac on that side. */
    private final IntConsumer turn;
    boolean before, after;
    private float downX, downY;
    private boolean dragging;
    private VelocityTracker speed;

    Stage(Context c, Backdrop backdrop, IntConsumer turn) {
        super(c);
        this.backdrop = backdrop;
        this.turn = turn;
        slop = ViewConfiguration.get(c).getScaledTouchSlop();
        setClipChildren(false);
    }

    private void follow(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            downX = e.getX();
            downY = e.getY();
            dragging = false;
            if (speed != null) speed.recycle();
            speed = VelocityTracker.obtain();
        }
        if (speed != null) speed.addMovement(e);
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent e) {
        follow(e);
        if (e.getActionMasked() == MotionEvent.ACTION_MOVE && (before || after)) {
            float dx = Math.abs(e.getX() - downX);
            if (dx > slop * 1.5f && dx > Math.abs(e.getY() - downY) * 1.5f) dragging = true;
        }
        return dragging;
    }

    @Override
    @SuppressWarnings("ClickableViewAccessibility") // the dock's buttons do the same
    public boolean onTouchEvent(MotionEvent e) {
        int act = e.getActionMasked();
        if (act != MotionEvent.ACTION_DOWN) follow(e); // its start came through onInterceptTouchEvent
        float dx = e.getX() - downX;
        if (act == MotionEvent.ACTION_MOVE) {
            if (!dragging && (before || after) && Math.abs(dx) > slop * 1.5f && Math.abs(dx) > Math.abs(e.getY() - downY) * 1.5f) dragging = true;
            if (dragging) shift(dx * ((dx > 0 ? before : after) ? 0.55f : 0.12f));
        } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
            float v = 0;
            if (speed != null) {
                speed.computeCurrentVelocity(1000);
                v = speed.getXVelocity();
                speed.recycle();
                speed = null;
            }
            boolean far = Math.abs(dx) > Ui.dp(getContext(), 96) || Math.abs(v) > Ui.dp(getContext(), 500) && v * dx > 0;
            if (dragging && far && act == MotionEvent.ACTION_UP && (dx > 0 ? before : after)) turn.accept(dx > 0 ? -1 : 1);
            else settle();
            dragging = false;
        }
        return true;
    }

    private void shift(float x) {
        if (getChildCount() == 0) return;
        View v = getChildAt(0);
        v.animate().cancel();
        v.setTranslationX(x);
        v.setAlpha(1 - Math.min(0.5f, Math.abs(x) / Math.max(1, getWidth())));
        backdrop.shift(x * 0.35f);
    }

    private void settle() {
        if (getChildCount() > 0) getChildAt(0).animate().translationX(0).alpha(1).setDuration(180).start();
        backdrop.shift(0);
    }

    /** Puts another Mac on the stage; it comes in from that side (0: it is just there). */
    void put(View v, int from) {
        removeAllViews();
        addView(v, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        backdrop.shift(0);
        if (from == 0 || !ValueAnimator.areAnimatorsEnabled()) return;
        v.setTranslationX(from * Ui.dp(getContext(), 90));
        v.setAlpha(0);
        v.animate().translationX(0).alpha(1).setDuration(260).setInterpolator(new android.view.animation.DecelerateInterpolator(1.8f)).start();
    }

    /** Behind everything: the light of the Mac's scene, and its version's number, as large as the screen. */
    static final class Backdrop extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
        private final android.graphics.Rect inked = new android.graphics.Rect();
        private Scene was = Scene.HOME, now = Scene.HOME;
        private String number = "";
        private float turned = 1, shift;
        /** Where the Mac's face is, in this view. */
        private float faceX, faceY, faceW, clear;
        private ValueAnimator turning;

        Backdrop(Context c, Typeface face) {
            super(c);
            p.setTypeface(face);
            p.setTextAlign(Paint.Align.CENTER);
        }

        void show(Scene scene, String number, boolean animate) {
            this.number = number;
            if (turning != null) turning.cancel();
            was = now;
            now = scene;
            turned = 1;
            if (animate && was != now && ValueAnimator.areAnimatorsEnabled()) {
                turning = ValueAnimator.ofFloat(0, 1);
                turning.setDuration(320);
                turning.addUpdateListener(a -> {
                    turned = a.getAnimatedFraction();
                    invalidate();
                });
                turned = 0;
                turning.start();
            }
            invalidate();
        }

        void shift(float x) {
            if (shift == x) return;
            shift = x;
            invalidate();
        }

        /** @param clear over this line stand words */
        void face(float x, float y, float clear, float w) {
            if (faceX == x && faceY == y && faceW == w && this.clear == clear) return;
            this.clear = clear;
            faceX = x;
            faceY = y;
            faceW = w;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            c.drawColor(Ui.PAGE);
            if (w <= 0 || h <= 0) return;
            int high = Scene.mix(was.high, now.high, turned), middle = Scene.mix(was.middle, now.middle, turned), low = Scene.mix(was.low, now.low, turned);
            float far = Math.max(w, h), k = Ui.look == Look.BLACK ? 0.5f : Ui.dark ? 1 : 0.62f;
            glow(c, w, h, faceX, faceY, far * 0.62f, middle, 0.62f * k);
            glow(c, w, h, w * 0.02f, h * 1.02f, far * 0.6f, high, Ui.look == Look.BLACK ? 0.3f : Ui.dark ? 0.85f : 0.30f);
            glow(c, w, h, w, h * 0.98f, far * 0.42f, low, 0.42f * k);
            if (faceW > 0 && !number.isEmpty()) {
                float size = faceW * 0.76f, top = Math.max(clear - Ui.dp(getContext(), 10), faceY - faceW * 0.56f); // it looks over the Mac, clear of the words beside it
                p.setTextSize(size);
                p.getTextBounds(number, 0, number.length(), inked);
                p.setShader(new LinearGradient(0, top, 0, top + size,
                    Scene.alpha(Ui.dark ? now.accent : now.middle, Ui.dark ? 0.62f : 0.5f), Scene.alpha(Ui.dark ? now.accent : now.middle, 0.02f), Shader.TileMode.CLAMP));
                c.drawText(number, faceX + shift, top - inked.top, p);
                p.setShader(null);
            }
        }

        private void glow(Canvas c, float w, float h, float x, float y, float r, int color, float a) {
            p.setShader(new RadialGradient(x, y, Math.max(1, r), new int[] {Scene.alpha(color, a), Scene.alpha(color, a * 0.45f), Scene.alpha(color, 0)},
                new float[] {0, 0.45f, 1}, Shader.TileMode.CLAMP));
            c.drawRect(0, 0, w, h, p);
            p.setShader(null);
        }
    }
}
