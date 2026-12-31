package dev.hayate.android;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Switch;
import android.widget.TextView;

import java.io.File;

/** One Mac's settings: flat hairline-divided sections with crisp controls and minimal copy. */
public final class MacSettingsActivity extends Activity {
    private Machines.Mac mac;
    private TextView gpuDriverValue;
    private LinearLayout gpuWarning;
    private TextView gpuHardwareLine;
    /** What fits this device and this Mac's macOS (Recommend), once the device was looked at. */
    private LinearLayout advice;
    private LinearLayout diskCard;
    private TextView diskUsage;
    private Ui.Page page;
    private Hero hero;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        String dir = getIntent().getStringExtra("dir");
        if (dir == null) {
            finish();
            return;
        }
        mac = Machines.load(this, new File(dir));
        boolean running = getIntent().getBooleanExtra("running", false);
        page = new Ui.Page(this, getString(R.string.settings_title), null);
        Ui.spacer(page.column, 8);
        hero = new Hero(this, Scene.of(Catalog.majorOf(mac.osName())), running ? MacFace.AWAKE : mac.suspended() ? MacFace.PAUSED : MacFace.OFF,
            running ? null : LastLook.read(mac.dir), 132, mac.name, mac.osName());
        facts();
        page.column.addView(hero);
        LinearLayout[] columns = page.columns();
        LinearLayout col = columns[0], more = columns[1];

        if (running) {
            TextView runLine = Ui.text(this, getString(R.string.settings_running_note), 14, Ui.DIM);
            runLine.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), 0);
            col.addView(runLine);
        }

        advice = new LinearLayout(this);
        advice.setOrientation(LinearLayout.VERTICAL);
        col.addView(advice);

        // Name
        col.addView(Ui.heading(this, R.drawable.ic_edit, getString(R.string.settings_section_name)));
        LinearLayout nameSec = Ui.card(this);
        EditText name = Ui.field(this, mac.name, getString(R.string.settings_name_hint));
        name.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {}

            @Override
            public void afterTextChanged(Editable e) {
                String n = e.toString().trim();
                mac.name = n.isEmpty() ? "Mac" : n;
                hero.title.setText(mac.name);
                save();
            }
        });
        Ui.addRow(nameSec, name);
        col.addView(nameSec);

        // Memory and CPU
        col.addView(Ui.heading(this, R.drawable.ic_memory, getString(R.string.settings_section_memory)));
        LinearLayout hw = Ui.card(this);
        Ui.memoryRow(hw, getString(R.string.settings_macos_memory), mac.ramMb - mac.ramMb % 512, v -> {
            mac.ramMb = v;
            save();
        });
        TextView cpuWarning = Ui.text(this, getString(R.string.settings_cpus_heavy), 14, Ui.WARN);
        cpuWarning.setVisibility(Machines.heavyCpus(mac.cpus) ? View.VISIBLE : View.GONE);
        cpuWarning.setPadding(0, Ui.dp(this, 2), 0, Ui.dp(this, 6));
        Ui.sliderRow(hw, getString(R.string.settings_macos_cpus), 1, Machines.maxCpus(), 1, mac.cpus,
            v -> getString(R.string.settings_cpus_value, v), v -> {
                mac.cpus = v;
                save();
                cpuWarning.setVisibility(Machines.heavyCpus(v) ? View.VISIBLE : View.GONE);
            }).addView(cpuWarning);
        if (DeviceInfo.canLeaveLittle()) {
            Switch big = Ui.toggleRow(hw, getString(R.string.settings_big_cores), getString(R.string.settings_big_cores_note), mac.bigCores);
            big.setOnCheckedChangeListener((b, on) -> {
                mac.bigCores = on;
                save();
            });
        }
        Switch onStorage = Ui.toggleRow(hw, getString(R.string.settings_storage_memory), getString(R.string.settings_storage_memory_note), mac.storageMemory);
        onStorage.setOnCheckedChangeListener((b, on) -> {
            mac.storageMemory = on;
            save();
        });
        col.addView(hw);

        // Engine
        col.addView(Ui.heading(this, R.drawable.ic_bolt, getString(R.string.settings_section_engine)));
        LinearLayout eng = Ui.card(this);
        int[] notes = {R.string.settings_engine_fast_note, R.string.settings_engine_standard_note, R.string.settings_engine_compatible_note};
        TextView engineNote = Ui.text(this, "", 13, Ui.DIM);
        engineNote.setPadding(0, 0, 0, Ui.dp(this, 14));
        boolean runs = Machines.runsDirectly();
        Runnable showEngine = () -> engineNote.setText(getString(mac.engine == Machines.ENGINE_FAST && !runs
            ? R.string.settings_engine_fast_unavailable : notes[mac.engine]) + " " + getString(R.string.settings_engine_next_start));
        Ui.choiceRow(eng, getString(R.string.settings_engine),
            new String[] {getString(R.string.settings_engine_fast), getString(R.string.settings_engine_standard), getString(R.string.settings_engine_compatible)}, // by their numbers
            mac.engine, idx -> {
                mac.engine = idx;
                save();
                showEngine.run();
            });
        eng.addView(engineNote);
        showEngine.run();
        col.addView(eng);

        // Display
        col.addView(Ui.heading(this, R.drawable.ic_screen, getString(R.string.settings_section_display)));
        LinearLayout scr = Ui.card(this);
        final TextView[] resValueRef = new TextView[1];
        final Switch[] adaptiveRef = new Switch[1];
        Runnable updateResLabel = () -> {
            int[] s = Machines.screenSize(this, mac.screen, mac.adaptiveDisplay);
            if (resValueRef[0] != null) {
                resValueRef[0].setText(s[0] + " × " + s[1] + (s[2] > 0 ? " · HiDPI" : ""));
            }
            if (adaptiveRef[0] != null) {
                View rowBox = (View) adaptiveRef[0].getParent();
                setRowEnabled(rowBox, mac.screen != Machines.SCREEN_WIDE);
            }
        };
        resValueRef[0] = Ui.choiceRow(scr, getString(R.string.settings_resolution), "",
            new String[] {getString(R.string.settings_res_standard), getString(R.string.settings_res_sharp), getString(R.string.settings_res_wide), getString(R.string.settings_res_light)}, // by their numbers
            mac.screen, v -> {
                mac.screen = v;
                save();
                updateResLabel.run();
            });
        Switch adaptive = Ui.toggleRow(scr, getString(R.string.settings_adaptive_title), null, mac.adaptiveDisplay);
        adaptiveRef[0] = adaptive;
        adaptive.setOnCheckedChangeListener((b, on) -> {
            mac.adaptiveDisplay = on;
            save();
            updateResLabel.run();
        });
        Switch refresh = Ui.toggleRow(scr, getString(R.string.settings_refresh), getString(R.string.settings_refresh_note), mac.refreshEvents);
        refresh.setOnCheckedChangeListener((b, on) -> {
            mac.refreshEvents = on;
            save();
        });
        col.addView(scr);
        updateResLabel.run();

        // GPU Driver
        more.addView(Ui.heading(this, R.drawable.ic_gpu, getString(R.string.settings_section_gpu)));
        LinearLayout gpuSec = Ui.card(this);
        LinearLayout gpuRow = Ui.iconRow(this, R.drawable.ic_gpu, getString(R.string.settings_gpu_driver),
            currentDriverLabel(), Ui.TEXT, true, v ->
                startActivity(new Intent(this, GpuDriversActivity.class).putExtra("dir", mac.dir.getAbsolutePath())));
        gpuDriverValue = gpuRow.findViewWithTag("row_value");
        Ui.addRow(gpuSec, gpuRow);
        more.addView(gpuSec);
        gpuHardwareLine = Ui.tnum(Ui.text(this, getString(R.string.gpu_subtitle_unknown), 12, Ui.DIM));
        gpuHardwareLine.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), 0);
        more.addView(gpuHardwareLine);
        gpuWarning = new LinearLayout(this);
        gpuWarning.setOrientation(LinearLayout.VERTICAL);
        more.addView(gpuWarning);
        new Thread(() -> {
            GpuDrivers.GpuInfo info = GpuDrivers.detectGpu();
            boolean tooOld = GpuDrivers.tooOld(getApplicationContext());
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || gpuHardwareLine == null) return;
                gpuHardwareLine.setText(info.deviceName + " · Vulkan " + info.apiVersion);
                showDriverWarning(tooOld);
            });
        }, "idromac-gpu-detect").start();

        // Touch & Pointer
        more.addView(Ui.heading(this, R.drawable.ic_touch, getString(R.string.settings_section_input)));
        LinearLayout input = Ui.card(this);
        final LinearLayout[] trackpadRowRef = new LinearLayout[1];
        Runnable updateInputEnabled = () -> {
            if (trackpadRowRef[0] != null) setRowEnabled(trackpadRowRef[0], mac.touch == Machines.TOUCH_TRACKPAD);
        };
        Ui.choiceRow(input, getString(R.string.settings_touch_mode),
            new String[] {getString(R.string.touch_direct), getString(R.string.touch_trackpad), getString(R.string.touch_native)}, // by their numbers
            mac.touch, idx -> {
                mac.touch = idx;
                save();
                updateInputEnabled.run();
            });
        trackpadRowRef[0] = Ui.sliderRow(input, getString(R.string.settings_trackpad_speed), 50, 250, 10, mac.trackpadPercent,
            v -> v + "%", v -> {
                mac.trackpadPercent = v;
                save();
            });
        Switch reverse = Ui.toggleRow(input, getString(R.string.settings_reverse_scroll), null, mac.reverseScroll);
        reverse.setOnCheckedChangeListener((b, on) -> {
            mac.reverseScroll = on;
            save();
        });
        Ui.sliderRow(input, getString(R.string.settings_pointer_size), 1, 4, 1, mac.cursorScale,
            v -> getString(v == 1 ? R.string.settings_pointer_value_native : R.string.settings_pointer_value, v), v -> {
                mac.cursorScale = v;
                save();
            });
        TextView pointerNote = Ui.text(this, getString(R.string.settings_pointer_note), 12.5f, Ui.FAINT);
        pointerNote.setPadding(0, 0, 0, Ui.dp(this, 12));
        input.addView(pointerNote);
        updateInputEnabled.run();
        more.addView(input);

        // Startup
        more.addView(Ui.heading(this, R.drawable.ic_power, getString(R.string.settings_section_startup)));
        LinearLayout other = Ui.card(this);
        Switch verbose = Ui.toggleRow(other, getString(R.string.settings_verbose_boot), null, mac.verboseBoot);
        verbose.setOnCheckedChangeListener((b, on) -> {
            mac.verboseBoot = on;
            save();
        });
        if (!running) Ui.addRow(other, Ui.iconRow(this, R.drawable.ic_check, getString(R.string.setup_title), null, Ui.TEXT, true,
            v -> startActivity(new Intent(this, SetupActivity.class).putExtra("dir", mac.dir.getAbsolutePath()))));
        Ui.addRow(other, Ui.iconRow(this, R.drawable.ic_share, getString(R.string.logs_share), null, Ui.TEXT, true,
            v -> LogShare.share(this, "hayate-err.log", "hayate-err-1.log", "hayate-serial.log", MacSetup.LOG, "install.log")));
        more.addView(other);

        // Storage
        more.addView(Ui.heading(this, R.drawable.ic_disk, getString(R.string.settings_section_storage)));
        LinearLayout storage = Ui.card(this);
        LinearLayout st = new LinearLayout(this);
        st.setOrientation(LinearLayout.VERTICAL);
        st.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 14));
        long used = mac.bytesUsed(), size = mac.diskBytes();
        diskUsage = Ui.tnum(Ui.text(this, getString(R.string.settings_storage_usage, Ui.bytes(used), Ui.bytes(size)), 16, Ui.TEXT));
        st.addView(diskUsage);
        Ui.spacer(st, 8);
        ProgressBar bar = Ui.bar(this);
        bar.setProgress(size > 0 ? (int) Math.min(1000, used * 1000 / size) : 0);
        st.addView(bar);
        TextView path = Ui.text(this, mac.dir.getAbsolutePath(), 12, Ui.DIM);
        path.setTypeface(Typeface.MONOSPACE);
        path.setPadding(0, Ui.dp(this, 8), 0, 0);
        st.addView(path);
        Ui.addRow(storage, st);
        more.addView(storage);
        if (!running) {
            Ui.spacer(more, 8);
            diskCard = Ui.card(this);
            more.addView(diskCard);
            showDisk();
        }

        // The restore images are the app's, not this Mac's; here because this is where storage is looked for.
        RestoreImages.addSection(this, more);

        // Manage / Delete Mac
        more.addView(Ui.heading(this, R.drawable.ic_settings, getString(R.string.settings_section_danger)));
        LinearLayout manageSec = Ui.card(this);
        if (!running && mac.suspended()) {
            LinearLayout[] discard = new LinearLayout[1];
            discard[0] = Ui.iconRow(this, R.drawable.ic_suspend, getString(R.string.settings_discard_suspended), null, Ui.BAD, false, v ->
                Ui.dialog(this, getString(R.string.dialog_discard_suspended_title), getString(R.string.dialog_discard_suspended_message),
                    getString(R.string.dialog_discard), Ui.BAD, () -> {
                        Machines.discardSuspended(mac.dir);
                        discard[0].setEnabled(false);
                        discard[0].setAlpha(0.45f);
                    },
                    getString(R.string.dialog_cancel)));
            Ui.addRow(manageSec, discard[0]);
        }
        LinearLayout deleteRow = Ui.iconRow(this, R.drawable.ic_trash, getString(R.string.settings_delete_mac),
            null, running ? Ui.FAINT : Ui.BAD, false, running ? null : v -> confirmDelete(used));
        if (running) deleteRow.setAlpha(0.45f);
        Ui.addRow(manageSec, deleteRow);
        more.addView(manageSec);
    }

    private void facts() {
        int[] s = Machines.screenSize(this, mac.screen, mac.adaptiveDisplay);
        hero.facts(Ui.gb(mac.ramMb), getString(R.string.settings_cpus_value, mac.cpus), s[0] + " × " + s[1], Ui.bytes(mac.diskBytes()));
    }

    /** At the top: whether these are the settings recommended for this device and macOS, and one press to make them so. */
    private void showAdvice(DeviceInfo d) {
        advice.removeAllViews();
        int major = Catalog.majorOf(mac.osName());
        if (major == 0 || !d.lacks.isEmpty()) return;
        Recommend x = Recommend.settings(this, d, major);
        boolean same = x.matches(mac);
        Ui.spacer(advice, 8);
        LinearLayout c = Ui.card(this);
        LinearLayout head = new LinearLayout(this);
        head.setGravity(android.view.Gravity.CENTER_VERTICAL);
        head.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, same ? 14 : 4));
        TextView t = Ui.text(this, getString(R.string.rec_title_for, mac.osName()), 16, Ui.TEXT);
        t.setTypeface(Ui.medium());
        head.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (same) head.addView(Ui.badge(this, getString(R.string.rec_in_use), Ui.Tone.GREEN));
        c.addView(head);
        if (!same) {
            x.rows(this, c, d, false);
            Ui.spacer(c, 8);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            p.bottomMargin = Ui.dp(this, 14);
            c.addView(Ui.button(this, R.drawable.ic_check, getString(R.string.rec_use), Ui.SELECTED, v -> {
                x.apply(mac);
                save();
                recreate(); // every control below shows the new values
            }), p);
        }
        advice.addView(c);
    }

    /** How far the disk being made bigger is, in this process: it goes on when the page is left. */
    private static volatile int diskPercent;

    /** The part that makes the disk bigger: what to choose, how far it is, or why not. */
    private void showDisk() {
        if (diskCard == null) return;
        diskCard.removeAllViews();
        int now = (int) (mac.diskBytes() / DiskGrow.GB);
        int most = DiskGrow.most(mac.diskBytes(), mac.dir.getUsableSpace());
        diskUsage.setText(getString(R.string.settings_storage_usage, Ui.bytes(mac.bytesUsed()), Ui.bytes(mac.diskBytes())));
        if (DiskGrow.busy(mac.dir)) {
            LinearLayout box = diskBox();
            TextView t = Ui.tnum(Ui.text(this, "", 14.5f, Ui.TEXT));
            box.addView(t);
            Ui.spacer(box, 8);
            ProgressBar bar = Ui.bar(this);
            box.addView(bar);
            note(box, R.string.disk_growing_note);
            diskCard.setKeepScreenOn(true);
            new Runnable() {
                @Override
                public void run() {
                    if (isDestroyed()) return;
                    if (!DiskGrow.busy(mac.dir)) {
                        showDisk();
                        return;
                    }
                    t.setText(getString(R.string.disk_growing, diskPercent));
                    bar.setProgress(diskPercent * 10);
                    diskCard.postDelayed(this, 400);
                }
            }.run();
            return;
        }
        diskCard.setKeepScreenOn(false);
        if (mac.suspended() || most < now + DiskGrow.STEP_GB) {
            LinearLayout box = diskBox();
            TextView t = Ui.text(this, getString(R.string.disk_title), 14.5f, Ui.DIM);
            box.addView(t);
            note(box, mac.suspended() ? R.string.disk_suspended : now >= DiskGrow.MAX_GB - DiskGrow.STEP_GB ? R.string.disk_biggest : R.string.disk_no_room);
            return;
        }
        int[] gb = {now + DiskGrow.STEP_GB};
        Ui.sliderRow(diskCard, getString(R.string.disk_title), now + DiskGrow.STEP_GB, most, DiskGrow.STEP_GB, gb[0], v -> v + " GB", v -> gb[0] = v);
        LinearLayout box = diskBox();
        box.addView(Ui.text(this, getString(R.string.disk_note), 12.5f, Ui.FAINT));
        Ui.spacer(box, 10);
        box.addView(Ui.pill(this, getString(R.string.disk_button), false, v -> Ui.dialog(this, getString(R.string.disk_confirm_title, now, gb[0]),
            getString(R.string.disk_confirm), getString(R.string.disk_button), 0, () -> grow(gb[0]), getString(R.string.dialog_cancel))),
            new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private LinearLayout diskBox() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 14));
        Ui.addRow(diskCard, box);
        return box;
    }

    private void note(LinearLayout box, int text) {
        TextView t = Ui.text(this, getString(text), 12.5f, Ui.FAINT);
        t.setPadding(0, Ui.dp(this, 6), 0, 0);
        box.addView(t);
    }

    private void grow(int gb) {
        android.content.Context app = getApplicationContext();
        File dir = mac.dir;
        diskPercent = 0;
        Thread t = new Thread(() -> {
            String title, text;
            try {
                boolean itself = DiskGrow.run(app, dir, gb, p -> diskPercent = p);
                title = getString(R.string.disk_done, gb);
                text = itself ? getString(R.string.disk_done_itself) : getString(R.string.disk_done_command, DiskGrow.COMMAND);
            } catch (Exception e) {
                title = getString(R.string.disk_failed);
                text = getString(R.string.disk_failed_body, String.valueOf(e.getMessage()));
            }
            String head = title, body = text;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                showDisk();
                Ui.dialog(this, head, body, getString(android.R.string.ok), 0, null, null);
            });
        }, "idromac-disk");
        t.start();
        diskCard.postDelayed(() -> {
            if (!isDestroyed() && DiskGrow.busy(dir)) showDisk();
        }, 150);
    }

    private void confirmDelete(long usedBytes) {
        Ui.dialog(this,
            getString(R.string.dialog_delete_mac_title, mac.name),
            getString(R.string.dialog_delete_mac_message, Ui.bytes(usedBytes)),
            getString(R.string.dialog_delete), Ui.BAD, () -> {
                if (DiskGrow.busy(mac.dir)) return;
                Machines.forget(this, mac.dir);
                finish();
            },
            getString(R.string.dialog_cancel));
    }

    private static void setRowEnabled(View v, boolean enabled) {
        v.setAlpha(enabled ? 1f : 0.38f);
        setTreeEnabled(v, enabled);
    }

    private static void setTreeEnabled(View v, boolean enabled) {
        v.setEnabled(enabled);
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                setTreeEnabled(vg.getChildAt(i), enabled);
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        Ui.styleWindow(this, Ui.PAGE);
        if (mac != null) {
            mac = Machines.load(this, mac.dir);
            if (gpuDriverValue != null) gpuDriverValue.setText(currentDriverLabel());
            showDriverWarning(GpuDrivers.cachedTooOld());
            android.content.Context app = getApplicationContext();
            new Thread(() -> {
                DeviceInfo d = DeviceInfo.read(app);
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) showAdvice(d);
                });
            }, "idromac-advice").start();
        }
    }

    /** Under the driver row: a warning while this Mac would draw with a driver too old for it. */
    private void showDriverWarning(boolean systemTooOld) {
        if (gpuWarning == null) return;
        gpuWarning.removeAllViews();
        boolean custom = mac.gpuDriverId != null && !mac.gpuDriverId.isEmpty() && !mac.gpuDriverId.equals(GpuDrivers.SYSTEM)
            && GpuDrivers.envForDriver(this, mac.gpuDriverId) != null;
        if (!systemTooOld || custom) return;
        Ui.spacer(gpuWarning, 10);
        gpuWarning.addView(GpuDrivers.warningCard(this, GpuDrivers.tooOldMessage(this)));
    }

    private String currentDriverLabel() {
        if (mac.gpuDriverId != null && !mac.gpuDriverId.isEmpty()) {
            GpuDrivers.InstalledDriver d = GpuDrivers.findInstalled(this, mac.gpuDriverId);
            if (d != null) return d.displayTitle();
        }
        return getString(R.string.settings_gpu_system_default);
    }

    private void save() {
        Machines.save(this, mac);
        facts();
    }
}
