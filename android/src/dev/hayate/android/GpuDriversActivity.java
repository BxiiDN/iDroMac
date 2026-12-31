package dev.hayate.android;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Manages external Vulkan GPU drivers (Mesa Turnip, AdrenoTools .zip packages, standalone .so
 * drivers) in a flat hairline-separated list with sharp controls.
 */
public final class GpuDriversActivity extends Activity {
    private static final int REQ_IMPORT = 4001;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newCachedThreadPool();

    private Machines.Mac mac;
    private GpuDrivers.GpuInfo gpu;
    private DeviceInfo info;
    private Ui.Page page;
    private LinearLayout installedSec;
    private LinearLayout onlineSec;
    private TextView onlineStatus;
    private TextView refreshBtn;
    private LinearLayout warnBox;
    private LinearLayout findBox;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        String dir = getIntent().getStringExtra("dir");
        mac = dir != null ? Machines.load(this, new File(dir)) : null; // null: before the first Mac, whose driver this will be

        page = new Ui.Page(this, getString(R.string.gpu_title), getString(R.string.gpu_subtitle_unknown));
        LinearLayout col = page.column;

        warnBox = new LinearLayout(this);
        warnBox.setOrientation(LinearLayout.VERTICAL);
        col.addView(warnBox);

        findBox = new LinearLayout(this);
        findBox.setOrientation(LinearLayout.VERTICAL);
        col.addView(findBox);

        // Installed drivers section
        LinearLayout instHead = sectionHeader(getString(R.string.gpu_section_installed));
        TextView importBtn = Ui.pill(this, R.drawable.ic_import, getString(R.string.gpu_import_btn), false, v -> pickFile());
        instHead.addView(importBtn);
        col.addView(instHead);

        installedSec = Ui.card(this);
        col.addView(installedSec);

        // Online drivers section
        LinearLayout onlineHead = sectionHeader(getString(R.string.gpu_section_online));
        refreshBtn = Ui.pill(this, R.drawable.ic_refresh, getString(R.string.gpu_refresh), false, v -> loadOnline(true));
        onlineHead.addView(refreshBtn);
        col.addView(onlineHead);

        onlineSec = Ui.card(this);
        col.addView(onlineSec);
        onlineStatus = Ui.text(this, getString(R.string.gpu_loading), 14, Ui.DIM);
        onlineStatus.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), 0, 0);
        col.addView(onlineStatus);

        refreshInstalled();
        showFinder();
        io.execute(() -> {
            GpuDrivers.GpuInfo detected = GpuDrivers.detectGpu();
            DeviceInfo device = DeviceInfo.read(this);
            main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                gpu = detected;
                info = device;
                showFinder();
                if (page.subtitleView != null) {
                    page.subtitleView.setText(gpu.deviceName + " · Vulkan " + gpu.apiVersion);
                }
                refreshInstalled();
                loadOnline(false);
            });
        });
    }

    private LinearLayout sectionHeader(String label) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dp(this, 8), Ui.dp(this, 4), 0);
        TextView h = Ui.heading(this, label);
        h.setPadding(Ui.dp(this, 16), 0, Ui.dp(this, 8), 0);
        row.addView(h, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return row;
    }

    @Override
    protected void onResume() {
        super.onResume();
        Ui.styleWindow(this, Ui.PAGE);
        if (DriverFinder.last != null) DriverFinder.last.show(this::finderChanged);
        showFinder();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (DriverFinder.last != null) DriverFinder.last.show(null);
    }

    // ---- The best driver for this device (DriverFinder) ----

    private void find() {
        if (DriverFinder.busy(this)) {
            Ui.dialog(this, getString(R.string.gpu_find_title), getString(R.string.gpu_find_busy), getString(R.string.dialog_ok), 0, null, null);
            return;
        }
        DriverFinder.start(this, mac != null ? mac.dir : null).show(this::finderChanged);
        showFinder();
    }

    private void finderChanged() {
        if (isFinishing() || isDestroyed()) return;
        showFinder();
        if (!DriverFinder.last.done) return;
        reload();
        loadOnline(false); // some of it is installed now
    }

    /** The Mac's settings and the drivers may be others now. */
    private void reload() {
        if (mac != null) mac = Machines.load(this, mac.dir);
        refreshInstalled();
    }

    private void showFinder() {
        DriverFinder f = DriverFinder.last;
        boolean going = f != null && !f.done;
        findBox.setKeepScreenOn(going);
        findBox.removeAllViews();
        LinearLayout card = Ui.card(this);
        card.setPadding(Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16));
        boolean found = f != null && f.done && f.best != null;
        TextView title = Ui.text(this, !found ? getString(R.string.gpu_find_title) : getString(f.kept ? R.string.gpu_find_kept : R.string.gpu_find_best, f.best.title), 18, Ui.TEXT);
        title.setTypeface(Ui.medium());
        card.addView(title);
        String say = f == null ? getString(R.string.gpu_find_note) : going ? now(f) : f.stopped ? getString(R.string.gpu_find_note)
            : f.busy ? getString(R.string.gpu_find_busy) : !found ? getString(R.string.gpu_find_none) : found(f);
        if (f != null && f.done && f.offline && !f.stopped) say += "\n" + getString(R.string.gpu_find_offline);
        TextView note = Ui.tnum(Ui.text(this, say, 14, Ui.DIM));
        note.setPadding(0, Ui.dp(this, 4), 0, 0);
        card.addView(note);
        if (going) {
            android.widget.ProgressBar bar = Ui.bar(this);
            // Each driver a step of the bar, half of it the download.
            int n = f.tries.size(), k = f.at == null ? 0 : f.tries.indexOf(f.at);
            bar.setProgress(n == 0 ? 0 : (int) (1000 * (k + (f.percent >= 0 ? f.percent / 200f : 0.5f)) / n));
            ((LinearLayout.LayoutParams) bar.getLayoutParams()).topMargin = Ui.dp(this, 14);
            card.addView(bar);
        }
        if (f != null && !f.stopped) for (DriverFinder.Try t : new java.util.ArrayList<>(f.tries)) if (t.test != null || t.noDownload != null) card.addView(tried(t, found && t == f.best));
        if (found) {
            LinearLayout rows = new LinearLayout(this);
            rows.setOrientation(LinearLayout.VERTICAL);
            rows.setPadding(0, Ui.dp(this, 12), 0, 0);
            if (!f.set.isEmpty() && f.settings != null && info != null) {
                info.driver = f.best.id.equals(GpuDrivers.SYSTEM) ? "" : f.best.title;
                f.settings.rows(this, rows, info, false);
            }
            card.addView(rows);
            TextView tip = Ui.text(this, getString(R.string.gpu_find_fps_note) + "\n\n" + f.settings.tip, 14, Ui.DIM);
            tip.setPadding(0, Ui.dp(this, 10), 0, 0);
            card.addView(tip);
        }
        LinearLayout buttons = new LinearLayout(this);
        buttons.setPadding(0, Ui.dp(this, 12), 0, 0);
        if (going) buttons.addView(Ui.pill(this, getString(R.string.gpu_find_stop), false, v -> {
            f.stop();
            v.setEnabled(false);
            v.setAlpha(0.5f);
        }));
        else {
            buttons.addView(Ui.pill(this, R.drawable.ic_gpu, getString(f == null || f.stopped ? R.string.gpu_find_go : R.string.gpu_find_again), !found, v -> find()));
            if (found && f.canUndo()) buttons.addView(Ui.pill(this, getString(R.string.gpu_find_undo), false, v -> {
                f.undo();
                reload();
                showFinder();
                Toast.makeText(this, R.string.gpu_find_undone, Toast.LENGTH_SHORT).show();
            }));
        }
        card.addView(buttons);
        Ui.spacer(findBox, 8);
        findBox.addView(card);
    }

    private String now(DriverFinder f) {
        DriverFinder.Try t = f.at;
        int p = f.percent;
        return t == null ? getString(R.string.gpu_find_looking) : p >= 0 ? getString(R.string.gpu_find_loading, t.title, p) : getString(R.string.gpu_find_testing, t.title);
    }

    private String found(DriverFinder f) {
        StringBuilder s = new StringBuilder();
        if (!f.set.isEmpty()) s.append(getString(R.string.gpu_find_set, String.join(", ", f.set)));
        for (String n : f.left) s.append(s.length() > 0 ? "\n" : "").append(getString(R.string.gpu_find_suspended, n));
        return s.length() > 0 ? s.toString() : getString(R.string.gpu_find_next);
    }

    /** A driver that was tried, and how it did. */
    private View tried(DriverFinder.Try t, boolean best) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dp(this, 12), 0, 0);
        TextView name = Ui.text(this, t.title, 16, Ui.TEXT);
        row.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        boolean ok = t.test != null && t.test.ok;
        TextView how = Ui.badge(this, t.test != null ? t.test.words(this) : getString(R.string.gpu_find_no_download), best ? Ui.Tone.GREEN : ok ? Ui.Tone.BLUE : Ui.Tone.RED);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.leftMargin = Ui.dp(this, 10);
        row.addView(how, p);
        return row;
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        io.shutdownNow();
    }

    private void refreshInstalled() {
        installedSec.removeAllViews();
        String chosen = mac != null ? mac.gpuDriverId : GpuDrivers.resolve(this, "");
        boolean defaultActive = chosen.isEmpty() || chosen.equals(GpuDrivers.SYSTEM);
        // The warning, while this Mac would draw with the phone's own driver and it is too old.
        warnBox.removeAllViews();
        if (gpu != null && defaultActive && GpuDrivers.systemDriverTooOld()) {
            Ui.spacer(warnBox, 8);
            warnBox.addView(GpuDrivers.warningCard(this, GpuDrivers.tooOldMessage(this)));
        }
        Ui.addRow(installedSec, driverRow(
            getString(R.string.settings_gpu_system_default),
            gpu == null ? "" : GpuDrivers.systemDriverTooOld()
                ? gpu.deviceName + " · " + getString(R.string.vk_old_short, GpuDrivers.shortApi(gpu))
                : gpu.deviceName + tested(GpuDrivers.SYSTEM),
            defaultActive,
            false,
            v -> selectDriver(GpuDrivers.SYSTEM),
            null
        ));

        List<GpuDrivers.InstalledDriver> list = GpuDrivers.listInstalled(this);
        for (GpuDrivers.InstalledDriver d : list) {
            boolean active = d.id.equals(chosen);
            String sub = d.libraryName + (d.author != null && !d.author.isEmpty() ? " · " + d.author : "") + tested(d.id);
            Ui.addRow(installedSec, driverRow(
                d.displayTitle(),
                sub,
                active,
                true,
                v -> selectDriver(d.id),
                v -> confirmDelete(d)
            ));
        }
    }

    /** What is known of it, after the rest of its line. */
    private String tested(String id) {
        GpuTest t = GpuTest.of(this, id);
        return GpuTest.troubled(this, id) ? " · " + getString(R.string.gpu_test_troubled) : t != null ? " · " + t.words(this) : "";
    }

    private View driverRow(String title, String sub, boolean active, boolean canDelete,
                           View.OnClickListener onUse, View.OnClickListener onDelete) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 12));
        row.setBackground(Ui.pressable(this));
        row.setOnClickListener(onUse);

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        TextView t = Ui.text(this, title, 16, Ui.TEXT);
        info.addView(t);
        if (sub != null && !sub.isEmpty()) {
            TextView s = Ui.text(this, sub, 14, Ui.DIM);
            s.setPadding(0, Ui.dp(this, 2), 0, 0);
            info.addView(s);
        }
        row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        if (active) {
            TextView tag = Ui.badge(this, getString(R.string.gpu_active_badge), Ui.Tone.GREEN);
            LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            bp.leftMargin = Ui.dp(this, 10);
            row.addView(tag, bp);
        } else {
            TextView use = Ui.pill(this, getString(R.string.gpu_use), false, onUse);
            LinearLayout.LayoutParams up = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            up.leftMargin = Ui.dp(this, 10);
            row.addView(use, up);
        }

        if (canDelete && onDelete != null) {
            FrameLayout delBtn = new FrameLayout(this);
            int sz = Ui.dp(this, 48);
            LinearLayout.LayoutParams dp = new LinearLayout.LayoutParams(sz, sz);
            dp.leftMargin = Ui.dp(this, 6);
            delBtn.setBackground(Ui.rippleRound(0, Ui.RIPPLE, Ui.FULL));
            delBtn.setContentDescription(getString(R.string.gpu_delete));
            ImageView trash = Ui.icon(this, R.drawable.ic_trash, 17, Ui.DIM);
            delBtn.addView(trash, new FrameLayout.LayoutParams(Ui.dp(this, 17), Ui.dp(this, 17), Gravity.CENTER));
            delBtn.setOnClickListener(onDelete);
            row.addView(delBtn, dp);
        }
        return row;
    }

    private void selectDriver(String id) {
        if (mac != null) {
            mac.gpuDriverId = id;
            Machines.save(this, mac);
        } else GpuDrivers.setDefault(this, id);
        refreshInstalled();
    }

    private void confirmDelete(GpuDrivers.InstalledDriver d) {
        Ui.dialog(this,
            getString(R.string.gpu_delete),
            getString(R.string.gpu_delete_confirm, d.displayTitle()),
            getString(R.string.gpu_delete), Ui.BAD, () -> {
                GpuDrivers.deleteDriver(this, d.id);
                if (mac != null && d.id.equals(mac.gpuDriverId)) {
                    mac.gpuDriverId = GpuDrivers.resolve(this, "");
                    Machines.save(this, mac);
                }
                refreshInstalled();
            },
            getString(R.string.dialog_cancel));
    }

    private void pickFile() {
        Intent in = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        in.addCategory(Intent.CATEGORY_OPENABLE);
        in.setType("*/*");
        startActivityForResult(in, REQ_IMPORT);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_IMPORT && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            io.execute(() -> {
                try {
                    GpuDrivers.InstalledDriver imported = GpuDrivers.importFromUri(this, uri);
                    main.post(() -> {
                        Toast.makeText(this, getString(R.string.gpu_import_ok, imported.displayTitle()), Toast.LENGTH_SHORT).show();
                        selectDriver(imported.id);
                    });
                } catch (Exception e) {
                    main.post(() -> Toast.makeText(this, getString(R.string.gpu_import_fail, e.getMessage()), Toast.LENGTH_LONG).show());
                }
            });
        }
    }

    private void loadOnline(boolean forceRefresh) {
        if (gpu == null) return;
        onlineSec.removeAllViews();
        if (gpu.family == GpuDrivers.GpuFamily.NON_ADRENO) {
            refreshBtn.setVisibility(View.GONE);
            onlineStatus.setText(R.string.gpu_online_non_adreno);
            return;
        }
        onlineStatus.setText(R.string.gpu_loading);
        refreshBtn.setEnabled(false);
        refreshBtn.setAlpha(0.45f);
        io.execute(() -> {
            try {
                List<GpuDrivers.OnlineDriver> catalog = GpuDrivers.fetchOnlineCatalog(this, gpu, forceRefresh);
                main.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    refreshBtn.setEnabled(true);
                    refreshBtn.setAlpha(1f);
                    showOnline(catalog);
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    refreshBtn.setEnabled(true);
                    refreshBtn.setAlpha(1f);
                    onlineStatus.setText(getString(R.string.gpu_fetch_error, e.getMessage()));
                });
            }
        });
    }

    private void showOnline(List<GpuDrivers.OnlineDriver> catalog) {
        onlineSec.removeAllViews();
        if (catalog.isEmpty()) {
            onlineStatus.setText(R.string.gpu_no_online);
            return;
        }
        onlineStatus.setText("");
        for (GpuDrivers.OnlineDriver d : catalog) {
            Ui.addRow(onlineSec, onlineRow(d));
        }
    }

    private View onlineRow(GpuDrivers.OnlineDriver d) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 12));

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        TextView title = Ui.text(this, d.title, 16, Ui.TEXT);
        info.addView(title);

        info.addView(Ui.tnum(Ui.text(this, (d.recommended ? getString(R.string.gpu_recommended_badge) + " · " : "") + d.notes, 14, Ui.DIM)));
        row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        boolean already = GpuDrivers.findInstalled(this, d.id) != null;
        TextView btn = Ui.pill(this,
            already ? R.drawable.ic_check : R.drawable.ic_download,
            already ? getString(R.string.gpu_installed_badge) : getString(R.string.gpu_download),
            false, null);
        if (already) btn.setAlpha(0.55f);
        btn.setOnClickListener(v -> {
            btn.setEnabled(false);
            Ui.setLeadingIcon(this, btn, R.drawable.ic_download, 18, Ui.PRIMARY, 8);
            btn.setText(getString(R.string.gpu_downloading, 0));
            io.execute(() -> {
                try {
                    GpuDrivers.InstalledDriver inst = GpuDrivers.downloadAndInstall(this, d, pct ->
                        main.post(() -> btn.setText(getString(R.string.gpu_downloading, pct))));
                    main.post(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        btn.setText(R.string.gpu_installed_badge);
                        Ui.setLeadingIcon(this, btn, R.drawable.ic_check, 18, Ui.PRIMARY, 8);
                        btn.setAlpha(0.55f);
                        btn.setEnabled(true);
                        Toast.makeText(this, getString(R.string.gpu_download_ok, inst.displayTitle()), Toast.LENGTH_SHORT).show();
                        selectDriver(inst.id);
                    });
                } catch (Exception e) {
                    main.post(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        btn.setText(R.string.gpu_download);
                        btn.setEnabled(true);
                        Toast.makeText(this, getString(R.string.gpu_download_fail, e.getMessage()), Toast.LENGTH_LONG).show();
                    });
                }
            });
        });
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bp.leftMargin = Ui.dp(this, 10);
        row.addView(btn, bp);
        return row;
    }
}
