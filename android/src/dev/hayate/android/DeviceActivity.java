package dev.hayate.android;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * "Device Check": whether this phone or tablet can run macOS, part by part, then for every macOS version how well it fits and
 * the settings that suit it here ({@link Recommend}), with a button that starts a new Mac with them.
 */
public final class DeviceActivity extends Activity {
    private Ui.Page page;
    private DeviceInfo device;
    private List<Catalog.Series> series;
    /** The version whose settings are shown, or 0. */
    private int open;
    private boolean diagnosing;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        page = new Ui.Page(this, getString(R.string.device_title), getString(R.string.device_subtitle));
        page.action(R.drawable.ic_refresh, getString(R.string.device_again), v -> look());
        say(getString(R.string.device_looking));
    }

    @Override
    protected void onResume() {
        super.onResume();
        Ui.styleWindow(this, Ui.PAGE);
        look(); // again on each return: a driver may have been installed, or storage freed
    }

    private void say(String s) {
        page.column.removeAllViews();
        TextView t = Ui.text(this, s, 16, Ui.DIM);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, Ui.dp(this, 96), 0, 0);
        page.column.addView(t);
    }

    private void look() {
        Context app = getApplicationContext();
        new Thread(() -> {
            DeviceInfo d = DeviceInfo.read(app);
            List<Catalog.Series> all = Catalog.load(app);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                boolean first = device == null;
                device = d;
                series = all;
                Catalog.Release best = Recommend.best(this, d, all);
                if (first && best != null) open = best.major;
                show();
            });
        }, "idromac-device").start();
    }

    private void show() {
        int scrolled = page.scroll.getScrollY();
        LinearLayout col = page.column;
        col.removeAllViews();
        Ui.spacer(col, 8);
        col.addView(summary());
        LinearLayout[] columns = page.columns();
        col = columns[0];

        col.addView(Ui.heading(this, R.drawable.ic_device_check, getString(R.string.device_section_parts)));
        LinearLayout parts = Ui.card(this);
        DeviceInfo d = device;
        part(parts, R.string.device_cpu, d.chip + (d.cores.isEmpty() ? "" : "\n" + d.cores),
            !d.lacks.isEmpty() ? getString(R.string.device_cpu_no, d.lacks) : getString(d.direct ? R.string.device_cpu_direct : R.string.device_cpu_translated),
            !d.lacks.isEmpty() ? Recommend.NO : d.direct ? Recommend.GOOD : Recommend.CARE);
        part(parts, R.string.device_memory, getString(R.string.device_memory_value, d.ramGb, Ui.bytes(d.freeMb << 20), Ui.bytes(d.swapMb << 20)),
            getString(d.ramGb >= 12 ? R.string.device_memory_good : d.ramGb >= 6 ? R.string.device_memory_care : R.string.device_memory_no),
            d.ramGb >= 12 ? Recommend.GOOD : d.ramGb >= 6 ? Recommend.CARE : Recommend.NO);
        long least = Long.MAX_VALUE, most = 0;
        for (Catalog.Series s : series) {
            long n = Recommend.needs(this, s.preferred());
            least = Math.min(least, n);
            most = Math.max(most, n);
        }
        if (most > 0) part(parts, R.string.device_storage, getString(R.string.device_storage_value, Ui.bytes(d.freeBytes)),
            d.freeBytes >= most ? getString(R.string.device_storage_good) : getString(R.string.device_storage_need, Ui.bytes(least), Ui.bytes(most)),
            d.freeBytes >= most ? Recommend.GOOD : d.freeBytes >= least ? Recommend.CARE : Recommend.FIX);
        int gpu = d.needsDriver() ? (d.adreno() ? Recommend.FIX : Recommend.NO) : d.adreno() ? Recommend.GOOD : Recommend.CARE;
        part(parts, R.string.device_gpu, d.gpu.deviceName + " · Vulkan " + GpuDrivers.shortApi(d.gpu)
                + (d.driver.isEmpty() ? "" : "\n" + getString(R.string.device_gpu_driver, d.driver)),
            getString(gpu == Recommend.FIX ? R.string.device_gpu_fix : gpu == Recommend.NO ? R.string.device_gpu_no
                : gpu == Recommend.CARE ? R.string.device_gpu_care : R.string.device_gpu_good), gpu);
        if (gpu == Recommend.FIX) {
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            p.bottomMargin = Ui.dp(this, 16);
            parts.addView(Ui.button(this, R.drawable.ic_gpu, getString(R.string.device_get_driver), Ui.SELECTED,
                v -> startActivity(new Intent(this, GpuDriversActivity.class))), p);
        }
        part(parts, R.string.device_android, "Android " + d.android, null, Recommend.GOOD); // an older one cannot install the app
        col.addView(parts);

        LinearLayout first = col;
        col = columns[1];
        col.addView(Ui.heading(this, R.drawable.ic_screen, getString(R.string.device_section_versions)));
        for (Catalog.Series s : series) {
            col.addView(version(s));
            Ui.spacer(col, 8);
        }
        note(col, getString(R.string.device_versions_note));

        if (page.wide()) col = first; // under the shorter column
        col.addView(Ui.heading(this, R.drawable.ic_info, getString(R.string.device_section_deep)));
        LinearLayout deep = Ui.card(this);
        Ui.addRow(deep, Ui.iconRow(this, R.drawable.ic_share, getString(R.string.device_deep), null, Ui.TEXT, true, v -> diagnose()));
        TextView n = Ui.text(this, getString(R.string.about_diagnose_note), 14, Ui.DIM);
        n.setPadding(0, 0, 0, Ui.dp(this, 12));
        deep.addView(n);
        col.addView(deep);
        page.scroll.post(() -> page.scroll.scrollTo(0, scrolled));
    }

    private void note(LinearLayout to, String s) {
        TextView t = Ui.text(this, s, 14, Ui.DIM);
        t.setPadding(Ui.dp(this, 16), Ui.dp(this, 4), Ui.dp(this, 16), 0);
        to.addView(t);
    }

    /** The answer first: whether macOS runs here, and which version suits best. */
    private View summary() {
        Catalog.Release r = Recommend.best(this, device, series);
        if (r == null) return new Hero(this, Scene.HOME, MacFace.BROKEN, null, 112, device.name, getString(R.string.err_no_catalog));
        Recommend x = Recommend.of(this, device, r);
        Hero h = new Hero(this, Scene.of(r.major), x.level == Recommend.NO ? MacFace.BROKEN : x.level == Recommend.FIX ? MacFace.OFF : MacFace.AWAKE, null, 112,
            getString(x.level == Recommend.NO ? R.string.device_answer_no : x.level == Recommend.FIX ? R.string.device_answer_fix
                : x.level == Recommend.CARE ? R.string.device_answer_care : R.string.device_answer_good),
            x.level == Recommend.NO ? x.why.get(0) : getString(R.string.device_best, r.name()) + (x.level == Recommend.FIX ? "\n" + x.why.get(0) : ""));
        h.facts(device.name, Recommend.levelWord(this, x.level));
        return h;
    }

    private void part(LinearLayout card, int what, String value, String means, int level) {
        LinearLayout r = new LinearLayout(this);
        r.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 14));
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.addView(Ui.text(this, getString(what), 14, Ui.DIM));
        words.addView(Ui.tnum(Ui.text(this, value, 16, Ui.TEXT)));
        if (means != null) {
            TextView m = Ui.text(this, means, 14, Ui.DIM);
            m.setPadding(0, Ui.dp(this, 2), 0, 0);
            words.addView(m);
        }
        r.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.leftMargin = Ui.dp(this, 12);
        r.addView(Ui.badge(this, Recommend.levelWord(this, level), Recommend.levelTone(level)), p);
        Ui.addRow(card, r);
    }

    /** One macOS series: how it fits; pressed, why, and the settings for it. */
    private View version(Catalog.Series s) {
        Catalog.Release r = s.preferred();
        Recommend x = Recommend.of(this, device, r);
        LinearLayout c = Ui.card(this);
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 14));
        head.addView(Ui.version(this, s.major, 44));
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.setPadding(Ui.dp(this, 14), 0, Ui.dp(this, 12), 0);
        TextView name = Ui.text(this, s.name(), 17, Ui.TEXT);
        name.setTypeface(Ui.medium());
        words.addView(name);
        Catalog.Release best = Recommend.best(this, device, series);
        boolean isBest = best != null && best.major == s.major && x.level != Recommend.NO;
        words.addView(Ui.text(this, isBest ? getString(R.string.device_suits_best) : x.why.isEmpty() ? r.version : x.why.get(0), 14, isBest ? Ui.PRIMARY : Ui.DIM));
        head.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        head.addView(Ui.badge(this, Recommend.levelWord(this, x.level), Recommend.levelTone(x.level)));
        boolean shown = open == s.major;
        head.setContentDescription(s.name() + ", " + Recommend.levelWord(this, x.level));
        head.setBackground(Ui.pressable(this));
        head.setOnClickListener(v -> {
            open = shown ? 0 : s.major;
            show();
        });
        c.addView(head);
        if (!shown) return c;

        StringBuilder why = new StringBuilder();
        for (String w : x.why) why.append(why.length() > 0 ? "\n" : "").append("• ").append(w);
        if (why.length() > 0) {
            TextView t = Ui.text(this, why.toString(), 14, Ui.TEXT);
            t.setPadding(0, 0, 0, Ui.dp(this, 12));
            c.addView(t);
        }
        if (x.level == Recommend.NO) return c;
        TextView h = Ui.text(this, getString(R.string.rec_title), 14, Ui.DIM);
        h.setTypeface(Ui.medium());
        h.setPadding(0, 0, 0, Ui.dp(this, 6));
        c.addView(h);
        x.rows(this, c, device, true);
        TextView tip = Ui.text(this, x.tip, 14, Ui.DIM);
        tip.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 14));
        c.addView(tip);
        boolean busy = Machines.running(this) != null || Machines.installing(this) != null;
        TextView go = Ui.button(this, R.drawable.ic_add, getString(R.string.device_make, r.name()), Ui.PRIMARY, v -> {
            if (Machines.installing(this) == null && Machines.running(this) == null) Machines.endIdleVm(this);
            startActivity(new Intent(this, NewMacActivity.class).putExtra(NewMacActivity.BUILD, r.build));
        });
        go.setEnabled(!busy);
        go.setAlpha(busy ? 0.4f : 1f);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.bottomMargin = Ui.dp(this, 16);
        c.addView(go, p);
        return c;
    }

    /** Tries the CPU, memory and storage the way the engine uses them (a few seconds), then shares the report with the logs. */
    private void diagnose() {
        if (diagnosing) return;
        diagnosing = true;
        android.widget.Toast.makeText(this, R.string.about_diagnose_running, android.widget.Toast.LENGTH_SHORT).show();
        Context app = getApplicationContext();
        DeviceInfo d = device;
        List<Catalog.Series> all = series;
        new Thread(() -> {
            StringBuilder report = new StringBuilder("iDroMac, Device Check\n");
            for (Catalog.Series s : all) report.append(Recommend.of(app, d, s.preferred())).append('\n');
            try {
                report.append('\n').append(Native.diagnose(app.getFilesDir().getPath()));
            } catch (Throwable t) {
                report.append("diagnostics failed: ").append(t).append('\n');
            }
            try (FileOutputStream out = new FileOutputStream(new File(app.getFilesDir(), "diagnostics.txt"))) {
                out.write(report.toString().getBytes(StandardCharsets.UTF_8));
            } catch (Exception ignored) {
            }
            runOnUiThread(() -> {
                diagnosing = false;
                if (isFinishing() || isDestroyed()) return;
                LogShare.share(this, "diagnostics.txt", "install.log", "hayate-err.log", "hayate-err-1.log", "hayate-serial.log");
            });
        }, "idromac-diagnose").start();
    }
}
