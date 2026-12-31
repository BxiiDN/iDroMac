package dev.hayate.android;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/** What a screen is about, at its top: a macOS version's scene with the Mac in it, and words in white over its shade. */
final class Hero extends LinearLayout {
    final TextView title, line;
    /** Short facts under the words. */
    private final Flow facts;
    private final MacFace face;

    /** @param faceDp the Mac's width, or 0 for none */
    Hero(Activity a, Scene scene, int state, Bitmap last, int faceDp, String name, String under) {
        super(a);
        setGravity(Gravity.CENTER_VERTICAL);
        int in = Ui.dp(a, faceDp >= 100 ? 20 : 16);
        setPadding(in, in, in, in);
        setBackground(picture(scene, Ui.CARD, false));
        LinearLayout words = new LinearLayout(a);
        words.setOrientation(VERTICAL);
        title = Ui.text(a, name, 20, 0xffffffff);
        title.setTypeface(Ui.display(a));
        title.setLetterSpacing(-0.02f);
        words.addView(title);
        line = Ui.tnum(Ui.text(a, under == null ? "" : under, 14, 0xffe6edf5));
        line.setPadding(0, Ui.dp(a, 3), 0, 0);
        line.setVisibility(under == null ? GONE : VISIBLE);
        words.addView(line);
        facts = new Flow(a, Ui.dp(a, 6));
        facts.setVisibility(GONE);
        LayoutParams fp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fp.topMargin = Ui.dp(a, 12);
        words.addView(facts, fp);
        addView(words, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (faceDp > 0) {
            face = new MacFace(a, faceDp < 100);
            face.pale = true;
            face.show(scene, state, last);
            face.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            LayoutParams p = new LayoutParams(Ui.dp(a, faceDp), Ui.dp(a, faceDp * 62 / 72));
            p.leftMargin = Ui.dp(a, 16);
            addView(face, p);
        } else face = null;
    }

    void facts(String... words) {
        facts.removeAllViews();
        for (String s : words) {
            if (s == null || s.isEmpty()) continue;
            TextView t = Ui.tnum(Ui.text(getContext(), s, 12, 0xffffffff));
            t.setTypeface(Ui.medium());
            t.setPadding(Ui.dp(getContext(), 10), Ui.dp(getContext(), 4), Ui.dp(getContext(), 10), Ui.dp(getContext(), 5));
            t.setBackground(Ui.round(0x80101a28, Ui.FULL));
            facts.addView(t);
        }
        facts.setVisibility(facts.getChildCount() > 0 ? VISIBLE : GONE);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (face != null) face.live(true);
    }

    @Override
    protected void onDetachedFromWindow() {
        if (face != null) face.live(false);
        super.onDetachedFromWindow();
    }

    /**
     * A scene as a background, dark enough for white words.
     *
     * @param tile all of it, for a number in its middle; else the side where words start
     */
    static Drawable picture(Scene scene, float radiusDp, boolean tile) {
        return new Drawable() {
            private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG | Paint.FILTER_BITMAP_FLAG);
            private Shader picture, shade;

            @Override
            protected void onBoundsChange(Rect b) {
                if (b.isEmpty()) return;
                // Half its size is enough: the scenes are soft.
                int w = Math.max(1, b.width() / 2), h = Math.max(1, b.height() / 2);
                BitmapShader s = new BitmapShader(scene.picture(w, h), Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                android.graphics.Matrix m = new android.graphics.Matrix();
                m.setScale((float) b.width() / w, (float) b.height() / h);
                m.postTranslate(b.left, b.top);
                s.setLocalMatrix(m);
                picture = s;
                shade = tile ? new LinearGradient(0, b.top, 0, b.bottom, 0x73060c16, 0xa6060c16, Shader.TileMode.CLAMP)
                    : new LinearGradient(b.left, 0, b.right, 0, new int[] {0xc7060c16, 0xad060c16, 0x33060c16}, new float[] {0, 0.6f, 1}, Shader.TileMode.CLAMP);
            }

            @Override
            public void draw(Canvas c) {
                if (picture == null) return;
                Rect b = getBounds();
                float r = Math.min(Ui.px(radiusDp), Math.min(b.width(), b.height()) / 2f);
                for (Shader s : new Shader[] {picture, shade}) {
                    p.setShader(s);
                    c.drawRoundRect(b.left, b.top, b.right, b.bottom, r, r, p);
                }
            }

            @Override
            public void setAlpha(int a) {}

            @Override
            public void setColorFilter(ColorFilter f) {}

            @Override
            public int getOpacity() {
                return PixelFormat.TRANSLUCENT;
            }
        };
    }

    /** Its children one after another, on as many lines as they need. */
    static final class Flow extends ViewGroup {
        private final int gap;

        Flow(android.content.Context c, int gap) {
            super(c);
            this.gap = gap;
        }

        @Override
        protected void onMeasure(int ws, int hs) {
            int w = MeasureSpec.getSize(ws);
            measureChildren(MeasureSpec.makeMeasureSpec(w, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            setMeasuredDimension(w, place(w, false));
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            place(r - l, true);
        }

        private int place(int w, boolean put) {
            int x = 0, y = 0, high = 0;
            boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            for (int i = 0; i < getChildCount(); i++) {
                android.view.View v = getChildAt(i);
                int cw = v.getMeasuredWidth(), ch = v.getMeasuredHeight();
                if (x > 0 && x + cw > w) {
                    x = 0;
                    y += high + gap;
                    high = 0;
                }
                if (put) {
                    int left = rtl ? w - x - cw : x;
                    v.layout(left, y, left + cw, y + ch);
                }
                x += cw + gap;
                high = Math.max(high, ch);
            }
            return y + high;
        }
    }
}
