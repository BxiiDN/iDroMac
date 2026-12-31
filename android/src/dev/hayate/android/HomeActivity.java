package dev.hayate.android;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.List;

/**
 * The launcher: one Mac at a time on a stage lit in its version's colours, as a display with a face (MacFace), and a dock
 * with all the Macs and what else the app does. One Mac runs at a time (in the ":vm" process).
 */
public final class HomeActivity extends Activity {
    /** The palette this screen was built with: a theme change (Settings, or Android's) rebuilds it. */
    private Look built;
    private Typeface display;
    private Stage.Backdrop backdrop;
    private LinearLayout root, bar;
    private Dock dock;
    private TextView room;
    private Stage stage;
    private MacFace face;

    private List<Machines.Mac> macs = new java.util.ArrayList<>();
    private File installing, running;
    /** The folder of the Mac on the stage. */
    private String chosen;
    /** By folder: whether macOS's first setup is still to be done (MacSetup.state). */
    private final java.util.Map<String, Integer> setups = new java.util.HashMap<>();
    /** Android's own Vulkan driver is too old and there is no other: a Mac would show nothing. */
    private boolean needsDriver;
    private boolean resumed;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Ui.applyTheme(this);
        built = Ui.look;
        display = Ui.display(this);
        FrameLayout all = new FrameLayout(this);
        backdrop = new Stage.Backdrop(this, display);
        all.addView(backdrop);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setClipChildren(false);
        all.addView(root);
        root.addView(bar());
        stage = new Stage(this, backdrop, by -> {
            int at = index() + by;
            if (at >= 0 && at < macs.size()) choose(macs.get(at), by);
        });
        root.addView(stage, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        HorizontalScrollView shelf = new HorizontalScrollView(this);
        shelf.setHorizontalScrollBarEnabled(false);
        shelf.setFillViewport(true);
        LinearLayout middle = new LinearLayout(this);
        middle.setPaddingRelative(side() - dp(8), 0, 0, 0); // under the words
        middle.setClipToPadding(false);
        middle.setClipChildren(false);
        shelf.setClipChildren(false);
        dock = new Dock(this);
        middle.addView(dock);
        shelf.addView(middle);
        root.addView(shelf);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets s = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(s.left, s.top, s.right, s.bottom);
            return insets;
        });
        getWindow().setDecorFitsSystemWindows(false);
        setContentView(all);
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) debugOpen(getIntent());
    }

    @Override
    protected void onNewIntent(Intent in) {
        super.onNewIntent(in);
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            debugOpen(in);
            if (in.getStringExtra("debug_open") != null && in.getStringExtra("debug_open").startsWith("theme=")) recreate();
        }
    }

    /** Debug builds only, for screenshots from adb (no taps there):
        am start -n app.imacpad6.pipa/dev.hayate.android.HomeActivity --es debug_open new|device|settings|app_settings|gpu|about|licenses[N]|theme=0..2|install=BUILD [--es name N --es env "K=V;K=V" --ez download true] [--ei scroll DP] */
    private void debugOpen(Intent in) {
        String what = in != null ? in.getStringExtra("debug_open") : null;
        if (what == null) return;
        Ui.debugScroll = in.getIntExtra("scroll", 0);
        List<Machines.Mac> macs = Machines.all(this);
        if (what.equals("new")) startActivity(new Intent(this, NewMacActivity.class).putExtra("env", in.getStringExtra("env")));
        else if (what.equals("gpu") && !macs.isEmpty())
            startActivity(new Intent(this, GpuDriversActivity.class).putExtra("dir", macs.get(0).dir.getAbsolutePath()));
        else if (what.equals("app_settings")) startActivity(new Intent(this, SettingsActivity.class));
        else if (what.equals("about")) startActivity(new Intent(this, AboutActivity.class));
        else if (what.startsWith("licenses"))
            startActivity(new Intent(this, LicensesActivity.class).putExtra("part", what.length() > 8 ? Integer.parseInt(what.substring(8)) : -1));
        else if (what.equals("device")) startActivity(new Intent(this, DeviceActivity.class));
        else if (what.startsWith("install="))
            startActivity(new Intent(this, NewMacActivity.class).putExtra("debug_install", what.substring(8))
                .putExtra("name", in.getStringExtra("name")).putExtra("env", in.getStringExtra("env"))
                .putExtra("download", in.getBooleanExtra("download", false)));
        else if (what.startsWith("theme=")) Look.choose(this, Integer.parseInt(what.substring(6)));
        else if (what.equals("settings") && !macs.isEmpty())
            startActivity(new Intent(this, MacSettingsActivity.class).putExtra("dir", macs.get(0).dir.getAbsolutePath()));
    }

    @Override
    protected void onResume() {
        super.onResume();
        Ui.applyTheme(this);
        if (Ui.look != built) {
            recreate();
            return;
        }
        Ui.styleWindow(this, Ui.PAGE);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarContrastEnforced(false);
        needsDriver = needsDriver && GpuDrivers.listInstalled(this).isEmpty(); // back from the drivers, maybe with one
        resumed = true;
        Installer.wake(this); // an install whose process has ended goes on
        refresh();
        lookAtSetups();
        watch();
        if (!needsDriver) new Thread(() -> {
            if (!GpuDrivers.needsDriver(getApplicationContext())) return;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || needsDriver) return;
                needsDriver = true;
                refresh();
            });
        }, "idromac-gpu-detect").start();
    }

    private long lookShown;
    private final Runnable look = this::look;

    /** An install goes on, and ends, with this screen open. While a Mac runs, it may be suspended, shut down or stop with this screen open, and the picture of one just left is
     *  still being written. */
    private void watch() {
        root.removeCallbacks(look);
        if (resumed && (running != null || installing != null)) root.postDelayed(look, 900);
    }

    private void look() {
        if (!resumed) return;
        Machines.Mac m = current();
        if (!java.util.Objects.equals(installing, Machines.installing(this)) || !java.util.Objects.equals(running, Machines.running(this)) || m != null && LastLook.taken(m.dir) != lookShown) refresh();
        else if (installNow != null) sayInstall();
        watch();
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        root.removeCallbacks(look);
        if (face != null) face.live(false);
    }

    private static boolean same(File a, Machines.Mac m) {
        return a != null && a.getAbsolutePath().equals(m.dir.getAbsolutePath());
    }

    /** Which Macs still wait for macOS's first setup. Only those that are off: a running one's disk is its own. */
    private void lookAtSetups() {
        File running = Machines.running(this), busy = Machines.installing(this);
        List<Machines.Mac> macs = Machines.all(this);
        macs.removeIf(m -> same(running, m) || same(busy, m) || m.suspended() || m.problem(this) != null || DiskGrow.busy(m.dir));
        android.content.Context app = getApplicationContext();
        new Thread(() -> {
            java.util.Map<String, Integer> found = new java.util.HashMap<>();
            for (Machines.Mac m : macs) found.put(m.dir.getAbsolutePath(), MacSetup.state(app, m.dir));
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || found.equals(setups)) return;
                setups.clear();
                setups.putAll(found);
                refresh();
            });
        }, "idromac-setups").start();
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration c) {
        super.onConfigurationChanged(c);
        bar.getLayoutParams().height = dp(low() ? 48 : 72);
        refresh(); // folded, unfolded, resized, turned
    }

    private int dp(float v) {
        return Ui.dp(this, v);
    }

    /** The words beside the Mac, not under it. */
    private boolean beside() {
        android.content.res.Configuration c = getResources().getConfiguration();
        return c.screenWidthDp >= 560 && c.screenWidthDp > c.screenHeightDp * 1.05f;
    }

    /** A phone on its side, or a low window. */
    private boolean low() {
        return getResources().getConfiguration().screenHeightDp < 520;
    }

    private int side() {
        int w = getResources().getConfiguration().screenWidthDp;
        return dp(w >= 1000 ? 56 : w >= 600 ? 36 : 20);
    }

    /** A pane that lets the stage's light through. */
    private static Drawable glass(float radiusDp) {
        return Ui.outline(Scene.alpha(Ui.SURFACE, Ui.dark ? 0.65f : 0.72f), Ui.dark ? 0x26ffffff : 0x14000000, 1, radiusDp);
    }

    /** The app's name and maker, and how much room the device has now. */
    private View bar() {
        bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(low() ? 48 : 72)));
        TextView name = Ui.text(this, getString(R.string.app_name), 20, Ui.TEXT);
        name.setTypeface(display);
        name.setSingleLine(true);
        bar.addView(name);
        TextView by = Ui.text(this, getString(R.string.home_by), 13, Ui.DIM);
        by.setSingleLine(true);
        by.setPadding(dp(10), dp(3), dp(12), 0);
        bar.addView(by);
        room = Ui.tnum(Ui.text(this, "", 13, Ui.DIM));
        room.setGravity(Gravity.END);
        room.setSingleLine(true);
        bar.addView(room, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return bar;
    }

    // ---- Which Mac ----

    private int index() {
        for (int i = 0; i < macs.size(); i++) if (macs.get(i).dir.getAbsolutePath().equals(chosen)) return i;
        return -1;
    }

    private Machines.Mac current() {
        int i = index();
        return i < 0 ? null : macs.get(i);
    }

    private android.content.SharedPreferences kept() {
        return getSharedPreferences("app", MODE_PRIVATE);
    }

    private void choose(Machines.Mac m, int from) {
        chosen = m.dir.getAbsolutePath();
        kept().edit().putString("homeMac", chosen).apply();
        build(from);
    }

    private void refresh() {
        installing = Machines.installing(this);
        running = Machines.running(this);
        List<String> had = new java.util.ArrayList<>();
        for (Machines.Mac m : macs) had.add(m.dir.getAbsolutePath());
        macs = Machines.all(this);
        // A new Mac steps forward by itself; else the one chosen last, the one that runs, or the first.
        if (!had.isEmpty()) for (Machines.Mac m : macs) if (!had.contains(m.dir.getAbsolutePath())) chosen = m.dir.getAbsolutePath();
        if (current() == null) {
            chosen = running != null ? running.getAbsolutePath() : installing != null ? installing.getAbsolutePath() : kept().getString("homeMac", null);
            if (current() == null) chosen = macs.isEmpty() ? null : macs.get(0).dir.getAbsolutePath();
        }
        build(0);
    }

    // ---- The stage ----

    /** @param from the side the Mac on the stage comes in from, 0 when it is the same as before */
    private void build(int from) {
        Machines.Mac m = current();
        int at = index();
        boolean beside = beside(), low = low();
        stage.before = at > 0;
        stage.after = at >= 0 && at < macs.size() - 1;
        int s = side();
        bar.setPadding(s, 0, s, 0);
        String storage = Ui.bytes(getFilesDir().getUsableSpace()), memory = Ui.bytes(Machines.availableRamMb(this) << 20);
        room.setText(getResources().getConfiguration().screenWidthDp >= 480 ? getString(R.string.home_room, memory, storage) : "");

        int major = m != null ? Catalog.majorOf(m.osName()) : 0;
        Scene scene = Scene.of(major);
        backdrop.show(scene, major > 0 ? String.valueOf(major) : "", from != 0);

        face = new MacFace(this, false);
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.setGravity(Gravity.CENTER_VERTICAL);
        words.setPadding(s, dp(low ? 4 : 12), beside ? dp(8) : s, dp(low ? 8 : 16));
        notices(words);
        boolean says = words.getChildCount() > 0;
        if (m == null) welcome(words);
        else describe(words, m, scene);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(words);
        // What stands on the stage may reach over its edges, but not what is scrolled away under the dock.
        scroll.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> v.setClipBounds(new android.graphics.Rect(0, 0, r - l, b - t)));
        LinearLayout both = new LinearLayout(this);
        both.setClipChildren(false);
        both.setOrientation(beside ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        int around = dp(low ? 6 : beside ? 28 : 16);
        face.setPadding(0, 0, 0, 0);
        LinearLayout.LayoutParams fp = beside ? new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 11)
            : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, says ? 5 : getResources().getConfiguration().screenHeightDp < 900 ? 8 : 10);
        fp.setMargins(around, beside && !low ? dp(44) : around, beside ? s : around, beside ? around : dp(8));
        LinearLayout.LayoutParams wp = beside ? new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 9)
            : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, macs.isEmpty() ? 8 : 9);
        both.addView(beside ? scroll : face, beside ? wp : fp);
        both.addView(beside ? face : scroll, beside ? fp : wp);
        MacFace here = face;
        here.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (here == face) backdrop.face((l + r) / 2f + root.getPaddingLeft(), (t + b) / 2f + stage.getTop(), stage.getTop(), Math.min(r - l, (b - t) * 72 / 62f));
        });
        stage.put(both, from);
        if (resumed) face.live(true);
        buildDock(m, scene, from != 0);
    }

    /** What the whole app has to say first, whichever Mac stands here. */
    private void notices(LinearLayout words) {
        installNow = null;
        if (installing != null) {
            installNow = Ui.tnum(Ui.text(this, "", 14, Ui.TEXT));
            installNow.setPadding(dp(16), dp(12), dp(16), dp(12));
            installNow.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(Ui.RIPPLE), glass(20), Ui.round(0xffffffff, 20)));
            installNow.setOnClickListener(v -> newMac());
            sayInstall();
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            p.bottomMargin = dp(16);
            words.addView(installNow, p);
        }
        if (installing == null && Machines.installStoppedFile(this).exists()) {
            words.addView(installStoppedNote());
            Ui.spacer(words, 16);
        }
        if (installing == null && running == null && Machines.runningFile(this).exists()) {
            words.addView(sessionStoppedNote());
            Ui.spacer(words, 16);
        }
        if (needsDriver) {
            LinearLayout w = GpuDrivers.warningCard(this, GpuDrivers.tooOldMessage(this));
            Ui.spacer(w, 12);
            w.addView(Ui.button(this, R.drawable.ic_gpu, getString(R.string.device_get_driver), Ui.SELECTED,
                v -> startActivity(new Intent(this, GpuDriversActivity.class))),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            words.addView(w);
            Ui.spacer(words, 16);
        }
    }

    private TextView title(String s) {
        TextView t = Ui.text(this, s, 44, Ui.TEXT);
        t.setTypeface(display);
        t.setLineSpacing(0, 1.02f);
        t.setLetterSpacing(-0.02f);
        t.setMaxLines(2);
        t.setEllipsize(TextUtils.TruncateAt.END);
        // As large as it fits: a name may be one letter or a sentence.
        int w = getResources().getConfiguration().screenWidthDp;
        float size = low() ? 26 : w >= 1000 ? 46 : w >= 600 ? 36 : 30;
        if (s.length() > 10) size *= Math.max(0.55f, 10f / s.length() + 0.12f);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        return t;
    }

    /** No Mac yet. */
    private void welcome(LinearLayout words) {
        face.show(Scene.HOME, installing != null ? MacFace.AWAKE : MacFace.OFF, null);
        words.addView(title(getString(R.string.home_welcome)));
        TextView note = Ui.text(this, getString(R.string.home_welcome_note), 17, Ui.DIM);
        note.setPadding(0, dp(12), 0, dp(24));
        words.addView(note);
        Flow row = new Flow(this, dp(10));
        if (installing != null) row.addView(big(R.drawable.ic_download, getString(R.string.home_installing_open), Scene.HOME, v -> newMac()));
        else row.addView(big(R.drawable.ic_add, getString(R.string.home_new_mac), Scene.HOME, v -> newMac()));
        row.addView(other(R.drawable.ic_steps, getString(R.string.steps_show), v -> startActivity(new Intent(this, StepsActivity.class))));
        words.addView(row);
    }

    private void describe(LinearLayout words, Machines.Mac m, Scene scene) {
        boolean isRunning = same(running, m), isInstalling = same(installing, m), suspended = !isRunning && !isInstalling && m.suspended();
        String problem = isInstalling ? null : m.problem(this);
        lookShown = LastLook.taken(m.dir);
        Bitmap look = isRunning || suspended ? LastLook.read(m.dir) : null;
        face.show(scene, problem != null ? MacFace.BROKEN : suspended ? MacFace.PAUSED : isRunning || isInstalling ? MacFace.AWAKE : MacFace.OFF, look);

        String state = isInstalling ? getString(R.string.home_dock_installing) : isRunning ? getString(R.string.home_running_badge)
            : suspended ? getString(R.string.home_suspended_badge) : null;
        if (state != null) {
            LinearLayout line = new LinearLayout(this);
            line.setGravity(Gravity.CENTER_VERTICAL);
            View dot = new View(this);
            dot.setBackground(Ui.round(suspended ? Ui.WARN : Ui.PRIMARY, Ui.FULL));
            line.addView(dot, new LinearLayout.LayoutParams(dp(9), dp(9)));
            TextView t = Ui.text(this, state, 15, Ui.TEXT);
            t.setTypeface(Ui.medium());
            t.setPadding(dp(9), 0, 0, 0);
            line.addView(t);
            line.setPadding(0, 0, 0, dp(8));
            words.addView(line);
        }
        words.addView(title(m.name));
        String os = m.osName();
        TextView version = Ui.text(this, os != null ? os : "macOS", low() ? 16 : 19, Ui.DIM);
        version.setPadding(0, dp(6), 0, 0);
        words.addView(version);

        if (!isInstalling) {
            Ui.spacer(words, low() ? 12 : 24);
            LinearLayout facts = new LinearLayout(this);
            facts.setBaselineAligned(false);
            fact(facts, getString(R.string.device_memory), Ui.gb(m.ramMb));
            int[] px = Machines.screenSize(this, m.screen, m.adaptiveDisplay);
            fact(facts, getString(R.string.settings_section_display), px[0] + " × " + px[1]);
            long used = m.bytesUsed(), size = m.diskBytes();
            if (size > 0) fact(facts, getString(R.string.device_storage), getString(R.string.home_disk_usage, Ui.bytes(used), Math.round(size / (double) (1L << 30)) + " GB"));
            words.addView(facts);
            if (size > 0) {
                ProgressBar b = Ui.bar(this);
                b.setProgress((int) Math.min(1000, used * 1000 / size));
                LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4));
                bp.topMargin = dp(12);
                words.addView(b, bp);
            }
        }

        Ui.spacer(words, low() ? 14 : 24);
        Integer setup = isRunning || isInstalling || suspended || problem != null ? null : setups.get(m.dir.getAbsolutePath());
        boolean ask = setup != null && (setup == MacSetup.NEEDED || setup == MacSetup.LOCKED);
        actions(words, m, scene, isRunning, isInstalling, suspended, problem, ask);

        if (problem != null) note(words, getString(R.string.home_cannot_start, problem), Ui.BAD);
        else if (running != null && !isRunning) note(words, getString(R.string.home_another_running), Ui.DIM);
        else if (suspended) {
            Machines.Suspended s = Machines.Suspended.read(m);
            if (s == null || s.appUpdated != Machines.appUpdated(this)) note(words, getString(R.string.home_suspended_updated), Ui.DIM);
        }
        if ((isRunning || suspended) && m.firstRun()) note(words, getString(R.string.home_restart_once), Ui.DIM);
        if (setup != null && setup == MacSetup.WAITING) note(words, getString(R.string.home_setup_waiting), Ui.TEXT);
        if (ask) note(words, getString(setup == MacSetup.NEEDED ? R.string.home_setup_needed : R.string.home_setup_locked), Ui.DIM);
    }

    /** What can be done with the Mac on the stage. */
    private void actions(LinearLayout words, Machines.Mac m, Scene scene, boolean isRunning, boolean isInstalling, boolean suspended, String problem, boolean ask) {
        if (isInstalling) {
            words.addView(big(R.drawable.ic_download, getString(R.string.home_installing_open), scene, v -> newMac()));
            return;
        }
        boolean can = problem == null && installing == null && (running == null || isRunning);
        View.OnClickListener open = v -> startActivity(new Intent(this, MainActivity.class).putExtra("dir", m.dir.getAbsolutePath()));
        TextView go = big(R.drawable.ic_play, getString(isRunning ? R.string.home_open : suspended ? R.string.home_resume : R.string.home_start), scene, open);
        go.setEnabled(can);
        if (!can) go.setAlpha(0.4f);
        face.setContentDescription(m.name + ", " + go.getText().toString().trim());
        if (can) face.setOnClickListener(open); // a tap on the Mac itself starts it too
        Flow row = new Flow(this, dp(10));
        row.addView(go);
        row.addView(other(R.drawable.ic_settings, getString(R.string.home_settings), v -> startActivity(new Intent(this, MacSettingsActivity.class)
            .putExtra("dir", m.dir.getAbsolutePath()).putExtra("running", isRunning))));
        if (ask) row.addView(other(R.drawable.ic_check, getString(R.string.home_setup_go),
            v -> startActivity(new Intent(this, SetupActivity.class).putExtra("dir", m.dir.getAbsolutePath()))));
        words.addView(row);
    }

    private void fact(LinearLayout row, String what, String value) {
        LinearLayout f = new LinearLayout(this);
        f.setOrientation(LinearLayout.VERTICAL);
        f.setPadding(0, 0, dp(12), 0);
        f.addView(Ui.text(this, what, 13, Ui.DIM));
        TextView v = Ui.tnum(Ui.text(this, value, 16, Ui.TEXT));
        v.setTypeface(Ui.heavy());
        f.addView(v);
        row.addView(f, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, row.getChildCount() == 0 ? 0.8f : 1.1f));
    }

    private void note(LinearLayout words, String s, int color) {
        TextView t = Ui.text(this, s, 14, color);
        t.setPadding(0, dp(14), 0, 0);
        words.addView(t);
    }

    /** The one thing to press here, in the scene's own colour. */
    private TextView big(int icon, String s, Scene scene, View.OnClickListener click) {
        TextView b = Ui.button(this, 0, s, 0, click);
        b.setTextSize(17);
        b.setTypeface(Ui.heavy());
        b.setTextColor(Scene.ON_ACCENT);
        b.setMinHeight(dp(low() ? 48 : 58));
        b.setPadding(dp(28), dp(8), dp(34), dp(8));
        GradientDrawable fill = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[] {scene.accent, Scene.mix(scene.accent, scene.low, 0.55f)});
        fill.setCornerRadius(Ui.px(Ui.FULL));
        b.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x33000000), fill, Ui.round(0xffffffff, Ui.FULL)));
        Ui.setCenteredIconText(this, b, icon, s, 22, Scene.ON_ACCENT);
        b.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return b;
    }

    private TextView other(int icon, String s, View.OnClickListener click) {
        TextView b = Ui.button(this, 0, s, 0, click);
        b.setMinHeight(dp(low() ? 48 : 58));
        b.setPadding(dp(20), dp(8), dp(24), dp(8));
        b.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(Ui.RIPPLE), glass(Ui.FULL), Ui.round(0xffffffff, Ui.FULL)));
        Ui.setCenteredIconText(this, b, icon, s, 20, Ui.TEXT);
        return b;
    }

    private void newMac() {
        if (Machines.installing(this) == null && Machines.running(this) == null) Machines.endIdleVm(this);
        startActivity(new Intent(this, NewMacActivity.class));
    }

    // ---- The dock ----

    private void buildDock(Machines.Mac shown, Scene scene, boolean rise) {
        dock.removeAllViews();
        boolean low = low();
        int in = dp(low ? 8 : 14), head = dp(low ? 8 : 18);
        dock.setPadding(in, head + dp(low ? 4 : 8), in, dp(low ? 4 : 8));
        LinearLayout.LayoutParams place = (LinearLayout.LayoutParams) dock.getLayoutParams();
        place.setMargins(dp(12), 0, dp(12), dp(low ? 6 : 14));
        dock.setLayoutParams(place);
        View chosenItem = null;
        for (Machines.Mac m : macs) {
            boolean on = m == shown, runs = same(running, m) || same(installing, m);
            MacFace small = new MacFace(this, true);
            small.show(Scene.of(Catalog.majorOf(m.osName())), !same(installing, m) && m.problem(this) != null ? MacFace.BROKEN : runs ? MacFace.AWAKE : m.suspended() ? MacFace.PAUSED : MacFace.OFF, null);
            int at = macs.indexOf(m), was = index();
            View v = dockItem(small, m.name, on, runs, x -> {
                if (!on) choose(m, at > was ? 1 : -1);
            });
            dock.addView(v);
            if (on) chosenItem = v;
        }
        if (!macs.isEmpty()) {
            View line = new View(this);
            line.setBackgroundColor(Ui.dark ? 0x33ffffff : 0x26000000);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(1), dp(low ? 32 : 48));
            lp.setMargins(dp(8), dp(low ? 6 : 8), dp(8), 0);
            dock.addView(line, lp);
        }
        // While a Mac runs there is no making another; while one is being installed, its place leads there.
        boolean listed = false;
        for (Machines.Mac m : macs) listed |= same(installing, m);
        if (installing != null && !listed) dock.addView(tool(R.drawable.ic_download, getString(R.string.home_dock_installing), 0xff2fd08c, 0xff0b8f7a, v -> newMac()));
        else if (installing == null && running == null) dock.addView(tool(R.drawable.ic_add, getString(R.string.home_new_mac), 0xff2fd08c, 0xff0b8f7a, v -> newMac()));
        dock.addView(tool(R.drawable.ic_device_check, getString(R.string.device_title), 0xff28b4f0, 0xff1a5fd0, v -> startActivity(new Intent(this, DeviceActivity.class))));
        dock.addView(tool(R.drawable.ic_gpu, getString(R.string.gpu_title), 0xffb06cf5, 0xff6a35c9, v -> startActivity(new Intent(this, GpuDriversActivity.class))));
        dock.addView(tool(R.drawable.ic_steps, getString(R.string.steps_title), 0xffffb547, 0xffd9682b, v -> startActivity(new Intent(this, StepsActivity.class))));
        dock.addView(tool(R.drawable.ic_settings, getString(R.string.home_dock_app), 0xff7f93ab, 0xff3d4d63, v -> startActivity(new Intent(this, SettingsActivity.class))));
        dock.light(chosenItem, scene.accent, head, rise);
    }

    private View tool(int icon, String label, int light, int deep, View.OnClickListener click) {
        ImageView iv = Ui.icon(this, icon, 26, 0xffffffff);
        int in = dp(low() ? 9 : 12);
        iv.setPadding(in, in, in, in);
        GradientDrawable tile = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[] {light, deep});
        tile.setCornerRadius(Ui.px(low() ? 13 : 17));
        tile.setStroke(Math.max(1, dp(1)), 0x40ffffff);
        iv.setBackground(tile);
        iv.setElevation(dp(5));
        return dockItem(iv, label, false, false, click);
    }

    private View dockItem(View picture, String label, boolean on, boolean runs, View.OnClickListener click) {
        boolean low = low();
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        v.setGravity(Gravity.CENTER_HORIZONTAL);
        v.setPadding(dp(4), dp(low ? 4 : 6), dp(4), dp(low ? 2 : 5));
        v.setClipChildren(false);
        v.setClipToPadding(false);
        int size = dp(low ? 42 : 52);
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(size, size);
        if (picture instanceof MacFace) pp.width = dp(low ? 48 : 60);
        v.addView(picture, pp);
        if (!low) {
            TextView t = Ui.text(this, label, 12, on ? Ui.TEXT : Ui.DIM);
            if (on) t.setTypeface(Ui.medium());
            t.setGravity(Gravity.CENTER);
            t.setSingleLine(true);
            t.setEllipsize(TextUtils.TruncateAt.END);
            t.setPadding(0, dp(4), 0, 0);
            v.addView(t, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        View dot = new View(this);
        dot.setBackground(Ui.round(runs ? Ui.PRIMARY : 0, Ui.FULL));
        LinearLayout.LayoutParams dp = new LinearLayout.LayoutParams(dp(5), dp(5));
        dp.topMargin = dp(2);
        v.addView(dot, dp);
        v.setContentDescription(label);
        v.setSelected(on);
        v.setOnClickListener(click);
        float words = getResources().getConfiguration().fontScale;
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(low ? 60 : 88 * Math.max(1, Math.min(1.35f, words))), ViewGroup.LayoutParams.WRAP_CONTENT));
        return v;
    }

    /** Side by side, and on the next line what does not fit. */
    private static final class Flow extends ViewGroup {
        private final int gap;

        Flow(android.content.Context c, int gap) {
            super(c);
            this.gap = gap;
        }

        @Override
        protected void onMeasure(int ws, int hs) {
            setMeasuredDimension(MeasureSpec.getSize(ws), place(MeasureSpec.getSize(ws), true));
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            place(r - l, false);
        }

        private int place(int width, boolean measure) {
            int x = 0, y = 0, line = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View v = getChildAt(i);
                if (measure) v.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
                int w = v.getMeasuredWidth(), h = v.getMeasuredHeight();
                if (x > 0 && x + w > width) {
                    x = 0;
                    y += line + gap;
                    line = 0;
                }
                if (!measure) v.layout(x, y, x + w, y + h);
                x += w + gap;
                line = Math.max(line, h);
            }
            return y + line;
        }
    }

    /** How far the install is, wherever it runs. */
    private TextView installNow;

    private void sayInstall() {
        String s = Installer.now(this).trim();
        installNow.setText(s);
        installNow.setVisibility(s.isEmpty() ? View.GONE : View.VISIBLE);
    }

    /** The last install failed, or its process ended mid-way (a crash): what happened, a way to try again, and its log to share. */
    private View installStoppedNote() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16));
        c.setBackground(glass(20));
        TextView t = Ui.text(this, getString(R.string.home_install_stopped), 16, Ui.BAD);
        t.setTypeface(Ui.medium());
        c.addView(t);
        String why = "";
        try {
            why = new String(java.nio.file.Files.readAllBytes(Machines.installStoppedFile(this).toPath()), java.nio.charset.StandardCharsets.UTF_8).trim();
        } catch (Exception ignored) {
        }
        TextView b = Ui.text(this, (why.isEmpty() ? "" : why + "\n") + getString(R.string.home_install_stopped_body), 14, Ui.DIM);
        b.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 12));
        c.addView(b);
        if (Installer.canRetry(this) && running == null) {
            c.addView(Ui.button(this, R.drawable.ic_refresh, getString(R.string.inst_again), Ui.PRIMARY, v -> {
                Machines.endIdleVm(this);
                startActivity(new Intent(this, NewMacActivity.class).putExtra(NewMacActivity.AGAIN, true));
            }), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            Ui.spacer(c, 8);
        }
        c.addView(Ui.button(this, R.drawable.ic_share, getString(R.string.logs_share_install), Ui.SELECTED,
            v -> LogShare.share(this, "install.log")),
            new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        Ui.spacer(c, 8);
        c.addView(Ui.button(this, R.drawable.ic_check, getString(R.string.home_install_stopped_dismiss), Ui.CARD_ALT, v -> {
            Machines.installStoppedFile(this).delete();
            refresh();
        }), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return c;
    }

    /** The last session's process ended without the Mac being shut down or stopped: Android's reason, and the logs to share. */
    private View sessionStoppedNote() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16));
        c.setBackground(glass(20));
        TextView t = Ui.text(this, getString(R.string.home_session_stopped), 16, Ui.WARN);
        t.setTypeface(Ui.medium());
        c.addView(t);
        String why = ExitInfo.lastSince(this, Machines.runningFile(this).lastModified());
        TextView b = Ui.text(this, (why != null ? why + "\n" : "") + getString(R.string.home_session_stopped_body), 14, Ui.DIM);
        b.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 12));
        c.addView(b);
        LinearLayout row = new LinearLayout(this);
        row.setBaselineAligned(false);
        row.addView(Ui.button(this, R.drawable.ic_share, getString(R.string.logs_share), Ui.SELECTED,
            v -> LogShare.share(this, "hayate-err.log", "hayate-err-1.log", "hayate-serial.log", MacSetup.LOG)),
            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        p.leftMargin = Ui.dp(this, 8);
        row.addView(Ui.button(this, R.drawable.ic_check, getString(R.string.home_install_stopped_dismiss), Ui.CARD_ALT, v -> {
            Machines.runningFile(this).delete();
            refresh();
        }), p);
        c.addView(row);
        return c;
    }
}
