package dev.hayate.android;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.util.List;

/**
 * "Steps": from nothing to a Mac that runs, in five steps. It looks at the device and at the Macs there are, so it knows
 * which steps are done; the next one is open, with the button that does it.
 */
public final class StepsActivity extends Activity {
    private static final int CHECK = 0, READY = 1, INSTALL = 2, ACCOUNT = 3, START = 4, COUNT = 5;
    private static final int[] NAMES = {R.string.steps_check, R.string.steps_ready, R.string.steps_install, R.string.steps_account, R.string.steps_start};

    private Ui.Page page;
    /** The step whose words are shown: -1 none, -2 the next one. */
    private int open = -2;
    private Now now;

    /** How far things are. */
    private static final class Now {
        DeviceInfo device;
        Catalog.Release best;
        Recommend fit;
        /** Bytes that must be free to install {@link #best}. */
        long needs;
        File running, installing;
        /** The Mac the last two steps are about, or null. */
        Machines.Mac mac;
        /** Its {@link MacSetup#state}; DONE for one that runs or is suspended. */
        int setup;
        final boolean[] done = new boolean[COUNT];

        /** The first step to do, or COUNT. */
        int next() {
            for (int i = 0; i < COUNT; i++) if (!done[i]) return i;
            return COUNT;
        }

        boolean cannot() {
            return fit != null && fit.level == Recommend.NO && mac == null;
        }

        private boolean active(Machines.Mac m) {
            return running != null && running.getAbsolutePath().equals(m.dir.getAbsolutePath()) || m.suspended();
        }

        /** Reads disks and asks the GPU: not for the UI thread. */
        static Now look(Context c) {
            Now n = new Now();
            n.device = DeviceInfo.read(c);
            List<Catalog.Series> all = Catalog.load(c);
            n.best = Recommend.best(c, n.device, all);
            if (n.best != null) {
                n.fit = Recommend.of(c, n.device, n.best);
                n.needs = Recommend.needs(c, n.best);
            }
            n.running = Machines.running(c);
            n.installing = Machines.installing(c);
            String home = c.getSharedPreferences("app", MODE_PRIVATE).getString("homeMac", null);
            for (Machines.Mac m : Machines.all(c)) {
                if (n.installing != null && n.installing.getAbsolutePath().equals(m.dir.getAbsolutePath()) || m.problem(c) != null || DiskGrow.busy(m.dir)) continue;
                int s = n.active(m) ? MacSetup.DONE : MacSetup.state(c, m.dir);
                // The one that still needs something; else the one on the launcher; else the first.
                boolean open = open(m, s), had = n.mac != null && open(n.mac, n.setup);
                if (n.mac == null || open && !had || open == had && m.dir.getAbsolutePath().equals(home)) {
                    n.mac = m;
                    n.setup = s;
                }
            }
            boolean has = n.mac != null;
            n.done[CHECK] = has || n.fit != null && n.fit.level != Recommend.NO;
            n.done[READY] = n.done[CHECK] && !n.device.needsDriver() && (has || n.device.freeBytes >= n.needs);
            n.done[INSTALL] = has;
            n.done[ACCOUNT] = has && n.setup != MacSetup.NEEDED && !(n.setup == MacSetup.LOCKED && n.mac.neverStarted());
            n.done[START] = n.done[ACCOUNT] && n.setup != MacSetup.WAITING && (n.active(n.mac) || !n.mac.neverStarted());
            return n;
        }

        private static boolean open(Machines.Mac m, int setup) {
            return setup == MacSetup.NEEDED || setup == MacSetup.WAITING || !m.suspended() && m.neverStarted();
        }
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (saved != null) open = saved.getInt("open", -2);
        page = new Ui.Page(this, getString(R.string.steps_title), getString(R.string.steps_subtitle));
        TextView t = Ui.text(this, getString(R.string.device_looking), 16, Ui.DIM);
        t.setPadding(0, Ui.dp(this, 48), 0, 0);
        page.column.addView(t);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("open", open);
    }

    @Override
    protected void onResume() {
        super.onResume();
        Ui.styleWindow(this, Ui.PAGE);
        Context app = getApplicationContext();
        new Thread(() -> { // on each return: a step may have been done meanwhile
            Now n = Now.look(app);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (now != null && now.next() != n.next()) open = -2; // one step further
                now = n;
                show();
            });
        }, "idromac-steps").start();
    }

    private void show() {
        int scrolled = page.scroll.getScrollY();
        page.column.removeAllViews();
        Ui.spacer(page.column, 8);
        page.column.addView(summary());
        Ui.spacer(page.column, 16);
        LinearLayout[] columns = page.columns();
        int next = now.next(), shown = open == -2 ? next : open;
        for (int i = 0; i < COUNT; i++) columns[0].addView(step(i, next, i == shown));
        tips(columns[1]);
        page.scroll.post(() -> page.scroll.scrollTo(0, scrolled));
    }

    /** How far it is, and what comes next. */
    private View summary() {
        int next = now.next(), done = 0;
        for (boolean d : now.done) if (d) done++;
        boolean all = next == COUNT;
        int major = now.mac != null ? Catalog.majorOf(now.mac.osName()) : now.best != null ? now.best.major : 0;
        String line = now.cannot() ? now.fit.why.get(0) : all ? now.mac.name + ". " + getString(R.string.steps_all_note) : getString(R.string.steps_next, getString(NAMES[next]));
        return new Hero(this, Scene.of(major), now.cannot() ? MacFace.BROKEN : all ? MacFace.AWAKE : MacFace.OFF, null, 112,
            now.cannot() ? getString(R.string.device_answer_no) : all ? getString(R.string.steps_all) : getString(R.string.steps_progress, done, COUNT), line);
    }

    /** One step on the line that joins them. */
    private View step(int i, int next, boolean shown) {
        boolean done = now.done[i], isNext = i == next;
        LinearLayout row = new LinearLayout(this);
        row.addView(new Rail(this, i, done, isNext, i > 0, i < COUNT - 1), new LinearLayout.LayoutParams(Ui.dp(this, 48), ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout card = Ui.card(this);
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setMinimumHeight(Ui.dp(this, 60));
        TextView name = Ui.text(this, getString(NAMES[i]), 17, done || isNext ? Ui.TEXT : Ui.DIM);
        name.setTypeface(Ui.medium());
        head.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        String word = done ? getString(R.string.steps_done) : isNext ? getString(now.cannot() ? R.string.rec_level_no : R.string.steps_now) : null;
        if (word != null) head.addView(Ui.badge(this, word, done ? Ui.Tone.GREEN : now.cannot() ? Ui.Tone.RED : Ui.Tone.BLUE));
        head.setContentDescription(i + 1 + ". " + name.getText() + (word != null ? ", " + word : ""));
        head.setOnClickListener(v -> {
            open = shown ? -1 : i;
            show();
        });
        LinearLayout inCard = new LinearLayout(this);
        inCard.setOrientation(LinearLayout.VERTICAL);
        inCard.addView(head);
        if (shown) {
            words(inCard, i, next);
            Ui.spacer(inCard, 16);
        }
        card.addView(inCard);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        p.bottomMargin = Ui.dp(this, 10);
        row.addView(card, p);
        return row;
    }

    /** What the step is, how it stands, and the button for it. */
    private void words(LinearLayout to, int i, int next) {
        boolean later = i > next; // its turn has not come
        switch (i) {
            case CHECK:
                say(to, getString(R.string.steps_check_note), Ui.DIM);
                if (now.cannot()) say(to, now.fit.why.get(0), Ui.BAD);
                else if (now.best != null) say(to, getString(R.string.device_best, now.best.name()), Ui.TEXT);
                button(to, R.drawable.ic_device_check, getString(R.string.device_title), i, next, true, v -> startActivity(new Intent(this, DeviceActivity.class)));
                break;
            case READY:
                if (now.best != null) say(to, getString(R.string.steps_ready_note, now.best.name(), Ui.bytes(now.best.bytes), Ui.bytes(now.needs)), Ui.DIM);
                if (now.cannot()) break;
                boolean driver = now.device.needsDriver(), room = now.mac == null && now.device.freeBytes < now.needs;
                if (driver) say(to, getString(R.string.device_gpu_fix), Ui.WARN);
                if (room) say(to, getString(R.string.rec_fix_storage, Ui.bytes(now.needs), Ui.bytes(now.device.freeBytes)), Ui.WARN);
                if (driver) button(to, R.drawable.ic_gpu, getString(R.string.device_get_driver), i, next, true, v -> startActivity(new Intent(this, GpuDriversActivity.class)));
                if (room) button(to, R.drawable.ic_disk, getString(R.string.steps_free), driver ? COUNT : i, next, true, v -> storage());
                break;
            case INSTALL:
                say(to, getString(R.string.steps_install_note), Ui.DIM);
                boolean busy = now.installing != null;
                if (!busy && now.running != null) say(to, getString(R.string.new_busy), Ui.WARN);
                if (later) say(to, getString(R.string.steps_first), Ui.DIM);
                button(to, busy ? R.drawable.ic_download : R.drawable.ic_add, busy ? getString(R.string.home_installing_open)
                    : now.best != null ? getString(R.string.device_make, now.best.name()) : getString(R.string.home_new_mac), i, next, busy || now.running == null && !later, v -> newMac());
                break;
            case ACCOUNT:
                say(to, getString(R.string.steps_account_note), Ui.DIM);
                if (now.mac != null && now.setup == MacSetup.WAITING) say(to, getString(R.string.home_setup_waiting), Ui.TEXT);
                if (now.mac == null) say(to, getString(R.string.steps_first), Ui.DIM);
                boolean ask = now.mac != null && (now.setup == MacSetup.NEEDED || now.setup == MacSetup.LOCKED || now.setup == MacSetup.WAITING);
                if (ask || now.mac == null) button(to, R.drawable.ic_check, getString(R.string.setup_go), i, next, ask,
                    v -> startActivity(new Intent(this, SetupActivity.class).putExtra("dir", now.mac.dir.getAbsolutePath())));
                break;
            default:
                say(to, getString(R.string.steps_start_note), Ui.DIM);
                if (now.mac == null) say(to, getString(R.string.steps_first), Ui.DIM);
                boolean runs = now.mac != null && now.running != null && now.running.getAbsolutePath().equals(now.mac.dir.getAbsolutePath());
                boolean can = now.mac != null && now.installing == null && (now.running == null || runs);
                if (now.mac != null && !can) say(to, getString(now.installing != null ? R.string.setup_wait_install : R.string.home_another_running), Ui.WARN);
                button(to, R.drawable.ic_play, getString(runs ? R.string.home_open : now.mac != null && now.mac.suspended() ? R.string.home_resume : R.string.home_start)
                    + (now.mac != null ? " · " + now.mac.name : ""), i, next, can, v -> startActivity(new Intent(this, MainActivity.class).putExtra("dir", now.mac.dir.getAbsolutePath())));
        }
    }

    private void say(LinearLayout to, String s, int color) {
        TextView t = Ui.text(this, s, 15, color);
        t.setPadding(0, 0, 0, Ui.dp(this, 10));
        to.addView(t);
    }

    /** The next step's button is the one that stands out. */
    private void button(LinearLayout to, int icon, String s, int i, int next, boolean can, View.OnClickListener click) {
        TextView b = Ui.button(this, icon, s, i == next && can ? Ui.PRIMARY : Ui.SELECTED, click);
        b.setEnabled(can);
        b.setAlpha(can ? 1 : 0.4f);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = Ui.dp(this, 4);
        to.addView(b, p);
    }

    private void newMac() {
        if (Machines.installing(this) == null && Machines.running(this) == null) Machines.endIdleVm(this);
        Intent in = new Intent(this, NewMacActivity.class);
        if (now.best != null) in.putExtra(NewMacActivity.BUILD, now.best.build);
        startActivity(in);
    }

    private void storage() {
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_INTERNAL_STORAGE_SETTINGS));
        } catch (android.content.ActivityNotFoundException e) {
            startActivity(new Intent(android.provider.Settings.ACTION_SETTINGS));
        }
    }

    /** What to know once it runs. */
    private void tips(LinearLayout col) {
        TextView h = Ui.heading(this, R.drawable.ic_info, getString(R.string.steps_tips));
        if (page.wide()) h.setPadding(h.getPaddingLeft(), 0, h.getPaddingRight(), h.getPaddingBottom());
        col.addView(h);
        LinearLayout card = Ui.card(this);
        tip(card, R.drawable.ic_menu, getString(R.string.steps_tip_menu));
        tip(card, R.drawable.ic_touch, getString(R.string.steps_tip_touch));
        int major = now.mac != null ? Catalog.majorOf(now.mac.osName()) : now.best != null ? now.best.major : 0;
        tip(card, R.drawable.ic_bolt, getString(major == 0 || major >= 26 ? R.string.rec_tip_new : R.string.rec_tip_old));
        tip(card, R.drawable.ic_power, getString(R.string.steps_tip_off));
        tip(card, R.drawable.ic_warning, getString(R.string.steps_tip_keep));
        col.addView(card);
        col.addView(Ui.heading(this, R.drawable.ic_share, getString(R.string.device_section_deep)));
        LinearLayout help = Ui.card(this);
        Ui.addRow(help, Ui.iconRow(this, R.drawable.ic_share, getString(R.string.logs_share), null, Ui.TEXT, true,
            v -> LogShare.share(this, "install.log", "hayate-err.log", "hayate-err-1.log", "hayate-serial.log", MacSetup.LOG)));
        col.addView(help);
    }

    private void tip(LinearLayout card, int icon, String s) {
        LinearLayout r = Ui.iconRow(this, icon, s, null, Ui.TEXT, false, null);
        ((TextView) r.getChildAt(1)).setTextSize(15);
        Ui.addRow(card, r);
    }

    /** A step's number, ticked once it is done, on the line from the step before to the one after. */
    private static final class Rail extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int number;
        private final boolean done, next, before, after;

        Rail(Context c, int i, boolean done, boolean next, boolean before, boolean after) {
            super(c);
            number = i + 1;
            this.done = done;
            this.next = next;
            this.before = before;
            this.after = after;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO); // the card says it
        }

        @Override
        protected void onDraw(Canvas c) {
            float u = Ui.px(1), x = 17 * u, y = 30 * u, r = 15 * u;
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(2 * u);
            if (before) {
                p.setColor(done || next ? Ui.PRIMARY : Ui.OUTLINE);
                c.drawLine(x, 0, x, y - r, p);
            }
            if (after) {
                p.setColor(done ? Ui.PRIMARY : Ui.OUTLINE);
                c.drawLine(x, y + r, x, getHeight(), p);
            }
            if (done) p.setStyle(Paint.Style.FILL);
            p.setColor(done || next ? Ui.PRIMARY : Ui.OUTLINE);
            c.drawCircle(x, y, done ? r : r - u, p);
            if (done) {
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(2.4f * u);
                p.setStrokeCap(Paint.Cap.ROUND);
                p.setStrokeJoin(Paint.Join.ROUND);
                p.setColor(Ui.ON_PRIMARY);
                Path t = new Path();
                t.moveTo(x - 6 * u, y + 0.5f * u);
                t.lineTo(x - 1.8f * u, y + 4.8f * u);
                t.lineTo(x + 6.2f * u, y - 4.4f * u);
                c.drawPath(t, p);
                return;
            }
            p.setStyle(Paint.Style.FILL);
            p.setColor(next ? Ui.PRIMARY : Ui.DIM);
            p.setTypeface(Ui.heavy());
            p.setTextAlign(Paint.Align.CENTER);
            p.setTextSize(15 * u);
            c.drawText(String.valueOf(number), x, y - (p.ascent() + p.descent()) / 2, p);
        }
    }
}
