package dev.hayate.android;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Switch;
import android.widget.TextView;

import java.io.File;
import java.util.List;

/**
 * A new Mac: choose a macOS (a series, then its version), name the Mac and size it; then {@link Installer}
 * makes it, and this screen shows how far it is. It may be left meanwhile.
 */
public final class NewMacActivity extends Activity {
    private static final int ST_DOWNLOAD = Installer.ST_DOWNLOAD, ST_PREPARE = Installer.ST_PREPARE, STAGES = Installer.STAGES;
    /** Rough minutes for each stage on a flagship phone (the download's comes from its size). */
    private static final int[] MINUTES = {0, 3, 10, 10}; // a Fold7 takes 1, 3 and 7 for macOS 27.2

    /** How many of these screens there are, and whether one is in front. */
    static volatile int open;
    static volatile boolean visible;

    /** Install once more what failed, as it was asked for. */
    static final String AGAIN = "again";

    /** The build to have chosen when the screen opens (DeviceActivity). */
    static final String BUILD = "build";

    private final Handler main = new Handler(Looper.getMainLooper());
    private List<Catalog.Series> series;
    private Catalog.Series chosenSeries;
    private Catalog.Release chosen;
    private String nameValue;
    private int ramMb, diskIndex = 1;
    /** What this device offers, once it was looked at: from then on the settings are {@link Recommend}'s unless turned off. */
    private DeviceInfo device;
    private boolean useRecommended = true;
    private boolean keepImage;
    private boolean onChooser;
    /** The phone's own Vulkan driver is older than the Mac's screen needs (found in the background). */
    private boolean vkTooOld;
    private Ui.Page currentPage;

    // The progress screen's views, one row per stage.
    private FrameLayout[] stageBadgeWrap;
    private TextView[] stageBadgeNum, stageTitle, stageNote, stageDetail;
    private ImageView[] stageBadgeIcon;
    private ProgressBar[] stageBar;
    private LinearLayout[] stageRow;
    private TextView headline;
    private String cpuLacks = "";
    private LinearLayout doneBox;
    private TextView cancelBtn;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        open++;
        if (Installer.job == null && Installer.pending(this)) { // its process ended: it goes on
            MacService.startInstall(this, Installer.name(this));
            Installer.resume(this, false);
        }
        if (Installer.job != null) {
            progress();
            return;
        }
        if (Native.state() != Native.NOT_STARTED) {
            afresh(new Intent(this, NewMacActivity.class).putExtra(BUILD, getIntent().getStringExtra(BUILD)).putExtra(AGAIN, getIntent().getBooleanExtra(AGAIN, false)));
            return;
        }
        series = Catalog.load(this);
        ramMb = Machines.defaultRamMb(this);
        nameValue = uniqueName();
        boolean debug = (getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        if (debug && getIntent().getStringExtra("env") != null) Native.setEnv(getIntent().getStringExtra("env"));
        cpuLacks = Native.cpuLacks();
        boolean asked = choose(getIntent().getStringExtra(BUILD));
        chooser();
        Installer.Job again = saved == null && getIntent().getBooleanExtra(AGAIN, false) ? Installer.again(this) : null;
        if (again != null) begin(again);
        if (debug) debugInstall(getIntent());
        Context app = getApplicationContext();
        new Thread(() -> {
            if (Catalog.refresh(app)) {
                List<Catalog.Series> fresh = Catalog.load(app);
                main.post(() -> {
                    if (!onChooser || isFinishing()) return;
                    series = fresh;
                    chooser();
                });
            }
        }, "idromac-catalog").start();
        lookAtDevice(!asked);
    }

    @Override
    protected void onResume() {
        super.onResume();
        Ui.styleWindow(this, Ui.PAGE);
        visible = true;
        if (Installer.job != null && Installer.job.finished) Machines.installStoppedFile(this).delete(); // read here
        if (device != null && onChooser) lookAtDevice(false); // back from the drivers, maybe with one
    }

    @Override
    protected void onPause() {
        super.onPause();
        visible = false;
    }

    /** Opens this screen in a new process: the engine makes one machine in each. */
    private void afresh(Intent in) {
        finish();
        startActivity(in);
        ExitInfo.mark(this, "a new Mac needs a new process");
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    /** Chooses the release with this build. */
    private boolean choose(String build) {
        if (build != null) for (Catalog.Series s : series)
            for (Catalog.Release r : s.releases)
                if (r.build.equals(build)) {
                    chosenSeries = s;
                    chosen = r;
                    return true;
                }
        return false;
    }

    /** What this device offers, then the settings for it; {@code pick}: also the version that suits it best. */
    private void lookAtDevice(boolean pick) {
        Context app = getApplicationContext();
        new Thread(() -> {
            DeviceInfo d = DeviceInfo.read(app);
            main.post(() -> {
                if (!onChooser || isFinishing()) return;
                device = d;
                vkTooOld = d.needsDriver();
                Catalog.Release best = pick && !touched ? Recommend.best(this, d, series) : null;
                if (best != null) choose(best.build);
                chooser();
            });
        }, "idromac-device").start();
    }

    /** The user chose a version: it stays. */
    private boolean touched;

    // ---- What to install ----

    private String statusNote(Catalog.Release r) {
        switch (r.status()) {
            case Catalog.TESTED_OK: return getString(R.string.new_note_recommended);
            case Catalog.SUPPORTED: return getString(R.string.new_note_supported);
            default: return getString(R.string.new_note_untested_old);
        }
    }

    private void chooser() {
        int savedScrollY = currentPage != null ? currentPage.scroll.getScrollY() : 0;
        onChooser = true;
        if (series.isEmpty()) {
            currentPage = new Ui.Page(this, getString(R.string.new_title), null);
            currentPage.column.addView(Ui.text(this, getString(R.string.err_no_catalog), 15, Ui.BAD));
            return;
        }
        if (chosenSeries == null || !series.contains(chosenSeries)) {
            Catalog.Series pick = null;
            for (Catalog.Series s : series) {
                if (chosenSeries != null ? s.major == chosenSeries.major : s.preferred().status() == Catalog.TESTED_OK) {
                    pick = s;
                    break;
                }
            }
            String build = chosen != null ? chosen.build : null;
            chosenSeries = pick != null ? pick : series.get(0);
            chosen = null;
            for (Catalog.Release r : chosenSeries.releases) if (r.build.equals(build)) chosen = r;
            if (chosen == null) chosen = chosenSeries.preferred();
        }
        currentPage = new Ui.Page(this, getString(R.string.new_title), null);
        LinearLayout col = currentPage.column;
        if (!cpuLacks.isEmpty()) {
            col.addView(GpuDrivers.warningCard(this, getString(R.string.cpu_old_title), getString(R.string.cpu_old_body, cpuLacks)));
        } else if (vkTooOld) {
            // Say it before the hour-long install: macOS installs and runs, but shows nothing.
            col.addView(GpuDrivers.warningCard(this, GpuDrivers.tooOldMessage(this) + "\n\n" + getString(R.string.vk_old_new_note)));
            Ui.spacer(col, 10);
            col.addView(Ui.button(this, R.drawable.ic_gpu, getString(R.string.device_get_driver), Ui.SELECTED,
                v -> startActivity(new Intent(this, GpuDriversActivity.class))),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        // The version: its series, then the release, in one card.
        col.addView(Ui.heading(this, R.drawable.ic_download, getString(R.string.new_section_macos)));
        LinearLayout which = Ui.card(this);
        HorizontalScrollView strip = new HorizontalScrollView(this);
        strip.setHorizontalScrollBarEnabled(false);
        LinearLayout tiles = new LinearLayout(this);
        strip.addView(tiles);
        for (Catalog.Series s : series) {
            boolean on = s == chosenSeries;
            LinearLayout t = new LinearLayout(this);
            t.setOrientation(LinearLayout.VERTICAL);
            t.setGravity(Gravity.CENTER);
            t.setBackground(Hero.picture(Scene.of(s.major), Ui.CARD - 4, true));
            android.graphics.drawable.GradientDrawable ring = Ui.outline(0, on ? Ui.PRIMARY : 0, 3, Ui.CARD);
            t.setForeground(new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[] {ring, Ui.rippleRound(0, 0x33ffffff, Ui.CARD)}));
            t.setSelected(on);
            TextView number = Ui.text(this, String.valueOf(s.major), 22, 0xffffffff);
            number.setTypeface(Ui.display(this));
            number.setLineSpacing(0, 1f);
            t.addView(number, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            String sn = Catalog.seriesName(s.major);
            t.addView(Ui.text(this, sn != null ? sn : "macOS", 12, 0xffffffff),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            t.setOnClickListener(v -> {
                chosenSeries = s;
                chosen = s.preferred();
                touched = true;
                chooser();
            });
            LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(Ui.dp(this, 92), Ui.dp(this, 84));
            if (tiles.getChildCount() > 0) tp.leftMargin = Ui.dp(this, 8);
            tiles.addView(t, tp);
            if (on) strip.post(() -> strip.scrollTo(Math.max(0, t.getRight() - strip.getWidth()), 0));
        }
        HorizontalScrollView vs = new HorizontalScrollView(this);
        vs.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(this);
        vs.addView(chips);
        for (Catalog.Release r : chosenSeries.releases) {
            boolean on = r == chosen;
            TextView chip = Ui.tnum(Ui.text(this, r.version, 14, on ? Ui.ON_PRIMARY : Ui.DIM));
            chip.setTypeface(Ui.medium());
            chip.setGravity(Gravity.CENTER);
            chip.setMinHeight(Ui.dp(this, 48));
            chip.setPadding(Ui.dp(this, 16), 0, Ui.dp(this, 16), 0);
            chip.setBackground(Ui.rippleRound(on ? Ui.PRIMARY : Ui.CARD_ALT, Ui.RIPPLE, Ui.FULL));
            chip.setOnClickListener(v -> {
                chosen = r;
                touched = true;
                chooser();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (chips.getChildCount() > 0) lp.leftMargin = Ui.dp(this, 8);
            chips.addView(chip, lp);
            if (on) vs.post(() -> vs.scrollTo(Math.max(0, chip.getRight() - vs.getWidth()), 0));
        }
        LinearLayout.LayoutParams first = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        first.topMargin = Ui.dp(this, 16);
        which.addView(strip, first);
        LinearLayout.LayoutParams second = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        second.topMargin = Ui.dp(this, 8);
        which.addView(vs, second);

        // The chosen release: its build, its size, and whether it is known to work.
        LinearLayout what = new LinearLayout(this);
        what.setGravity(Gravity.CENTER_VERTICAL);
        what.setPadding(0, Ui.dp(this, 16), 0, Ui.dp(this, 16));
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.addView(Ui.tnum(Ui.text(this, chosen.name(), 16, Ui.TEXT)));
        words.addView(Ui.tnum(Ui.text(this, chosen.build + " · "
            + (chosen.local(this) != null ? getString(R.string.new_on_phone_short) : Ui.bytes(chosen.bytes)), 14, Ui.DIM)));
        what.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        what.addView(Ui.badge(this, statusNote(chosen),
            chosen.status() == Catalog.TESTED_OK ? Ui.Tone.GREEN : chosen.status() == Catalog.SUPPORTED ? Ui.Tone.BLUE : Ui.Tone.AMBER));
        which.addView(what);
        col.addView(which);

        // Machine config form
        LinearLayout form = Ui.card(this);
        EditText name = Ui.field(this, nameValue, getString(R.string.settings_name_hint));
        name.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {}

            @Override
            public void afterTextChanged(Editable e) {
                nameValue = e.toString();
            }
        });
        Ui.addRow(form, name);
        int[] sizes = Recommend.DISKS;
        Recommend rec = device != null ? Recommend.of(this, device, chosen) : null;
        if (rec != null) {
            if (useRecommended) { // also what the form shows first when they are turned off
                ramMb = rec.ramMb;
                for (int i = 0; i < sizes.length; i++) if (sizes[i] == rec.diskGb) diskIndex = i;
            }
            col.addView(advice(rec));
        }
        boolean own = rec == null || !useRecommended;
        if (own) Ui.memoryRow(form, getString(R.string.settings_macos_memory), ramMb, v -> ramMb = v);
        if (own) Ui.choiceRow(form, getString(R.string.new_disk), new String[] {"48 GB", "64 GB", "96 GB", "128 GB"}, diskIndex, i -> diskIndex = i);
        Switch keep = Ui.toggleRow(form, getString(R.string.new_keep_image), getString(R.string.new_keep_image_note), keepImage);
        keep.setOnCheckedChangeListener((b, on) -> keepImage = on);
        col.addView(Ui.heading(this, R.drawable.ic_screen, getString(R.string.new_section_mac)));
        col.addView(form);

        currentPage.footer(Ui.button(this, R.drawable.ic_download, getString(R.string.new_install_named, chosen.name()), Ui.PRIMARY, v -> {
            String n = nameValue.trim();
            start(n.isEmpty() ? "Mac" : n, ramMb, sizes[diskIndex], keepImage, own ? null : rec);
        }));

        if (savedScrollY > 0) {
            final Ui.Page p = currentPage;
            p.scroll.post(() -> p.scroll.scrollTo(0, savedScrollY));
        }
    }

    /** How the chosen version fits this device, and the settings for it: used unless switched off. */
    private View advice(Recommend x) {
        LinearLayout c = Ui.card(this);
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 4));
        TextView t = Ui.text(this, getString(R.string.rec_title_for, chosen.name()), 16, Ui.TEXT);
        t.setTypeface(Ui.medium());
        head.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        head.addView(Ui.badge(this, Recommend.levelWord(this, x.level), Recommend.levelTone(x.level)));
        c.addView(head);
        for (String w : x.why) {
            TextView b = Ui.text(this, w, 14, Ui.DIM);
            b.setPadding(0, 0, 0, Ui.dp(this, 6));
            c.addView(b);
        }
        if (x.level != Recommend.NO) {
            Switch use = Ui.toggleRow(c, getString(R.string.rec_use), getString(R.string.rec_use_note), useRecommended);
            use.setOnCheckedChangeListener((b, on) -> {
                useRecommended = on;
                chooser();
            });
            if (useRecommended) x.rows(this, c, device, true);
        }
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = Ui.dp(this, 16);
        c.setLayoutParams(p);
        return c;
    }

    private String uniqueName() {
        java.util.Set<String> names = new java.util.HashSet<>();
        for (Machines.Mac m : Machines.all(this)) names.add(m.name);
        String n = "Mac";
        for (int i = 2; names.contains(n); i++) n = "Mac " + i;
        return n;
    }

    // ---- Installing ----

    private void start(String name, int ram, int diskGb, boolean keep, Recommend rec) {
        Installer.Job j = new Installer.Job(chosen, name, chosen.local(this) != null);
        j.ramMb = ram;
        j.diskGb = diskGb;
        j.keepImage = keep;
        j.recommended = rec != null;
        begin(j);
    }

    private void begin(Installer.Job j) {
        if (Native.state() != Native.NOT_STARTED || Installer.job != null) {
            alert(getString(R.string.new_busy_title), getString(R.string.new_busy));
            return;
        }
        if (!cpuLacks.isEmpty()) {
            alert(getString(R.string.cpu_old_title), getString(R.string.cpu_old_body, cpuLacks));
            return;
        }
        long have = new File(j.release.file(this).getPath() + ".part").length(); // what is left to download is what needs room
        long need = (j.local ? 0 : Math.max(0, j.release.bytes - have)) + j.release.installedBytes();
        long free = new StatFs(getFilesDir().getPath()).getAvailableBytes();
        if (free < need) {
            alert(getString(R.string.new_no_space_title), getString(R.string.new_no_space, j.release.name(), Ui.bytes(need), Ui.bytes(free)));
            return;
        }
        Installer.start(this, j);
        MacService.startInstall(this, j.name);
        progress();
        // Without it Android shows nothing of an install in the background, and nothing at its end.
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[] {android.Manifest.permission.POST_NOTIFICATIONS}, 1);
    }

    /** Debug builds only, to run an install from adb (no taps there): am start -n app.imacpad6.pipa/dev.hayate.android.NewMacActivity
        --es debug_install BUILD [--es name NAME] [--es env "K=V;K=V"]. With an image that is on the phone already;
        --ez download true: image and boot ROM from Apple, as on a phone that never had a Mac. */
    private void debugInstall(android.content.Intent in) {
        String build = in != null ? in.getStringExtra("debug_install") : null;
        if (build == null) return;
        for (Catalog.Series s : series)
            for (Catalog.Release r : s.releases)
                if (r.build.equals(build)) chosen = r;
        if (chosen == null || !chosen.build.equals(build) || chosen.local(this) == null && !in.getBooleanExtra("download", false)) return;
        Installer.debugEnv = in.getStringExtra("env");
        Installer.debugFresh = in.getBooleanExtra("download", false);
        String n = in.getStringExtra("name");
        start(n != null ? n : nameValue, ramMb, 48, false, null);
    }

    private void alert(String title, String message) {
        Ui.dialog(this, title, message, getString(R.string.dialog_ok), 0, null, null);
    }

    private static int downloadMinutes(Catalog.Release r) {
        return (int) Math.max(1, Math.round(r.bytes / (25.0 * (1 << 20)) / 60));
    }

    /** The stages, all of them listed, the active one highlighted. */
    private void progress() {
        onChooser = false;
        doneShown = false;
        Installer.Job j = Installer.job;
        currentPage = new Ui.Page(this, getString(R.string.inst_title), getString(R.string.inst_subtitle, j.release.name(), j.name));
        LinearLayout col = currentPage.column;

        Hero top = new Hero(this, Scene.of(j.release.major), MacFace.AWAKE, null, 112, j.release.name(), "");
        headline = top.line;
        Ui.spacer(col, 8);
        col.addView(top);
        Ui.spacer(col, 12);
        LinearLayout[] columns = currentPage.columns();
        col = columns[0];

        String[] titles = {getString(R.string.stage_download), getString(R.string.stage_prepare), getString(R.string.stage_write),
            getString(R.string.stage_finish)};
        stageBadgeWrap = new FrameLayout[STAGES];
        stageBadgeNum = new TextView[STAGES];
        stageBadgeIcon = new ImageView[STAGES];
        stageTitle = new TextView[STAGES];
        stageNote = new TextView[STAGES];
        stageDetail = new TextView[STAGES];
        stageBar = new ProgressBar[STAGES];
        stageRow = new LinearLayout[STAGES];
        LinearLayout stagesSec = Ui.card(this);
        for (int i = 0; i < STAGES; i++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 12));
            LinearLayout line = new LinearLayout(this);
            line.setGravity(Gravity.CENTER_VERTICAL);

            FrameLayout badge = new FrameLayout(this);
            TextView num = Ui.tnum(Ui.text(this, String.valueOf(i + 1), 12.5f, Ui.DIM));
            num.setGravity(Gravity.CENTER);
            num.setTypeface(Ui.medium());
            badge.addView(num, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            ImageView icon = Ui.icon(this, R.drawable.ic_check, 14, 0xffffffff);
            icon.setVisibility(View.GONE);
            badge.addView(icon, new FrameLayout.LayoutParams(Ui.dp(this, 14), Ui.dp(this, 14), Gravity.CENTER));
            line.addView(badge, new LinearLayout.LayoutParams(Ui.dp(this, 24), Ui.dp(this, 24)));

            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.setPadding(Ui.dp(this, 16), 0, 0, 0);
            TextView title = Ui.text(this, titles[i], 16, Ui.TEXT);
            texts.addView(title);
            String est = i == ST_DOWNLOAD
                ? (j.local ? getString(R.string.stage_on_phone) : getString(R.string.stage_about_net, downloadMinutes(j.release), Ui.bytes(j.release.bytes)))
                : getString(R.string.stage_about, MINUTES[i]);
            TextView note = Ui.tnum(Ui.text(this, est, 14, Ui.DIM));
            texts.addView(note);
            line.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            row.addView(line);

            ProgressBar bar = Ui.bar(this);
            LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 4));
            bp.topMargin = Ui.dp(this, 12);
            row.addView(bar, bp);
            TextView detail = Ui.tnum(Ui.text(this, "", 14, Ui.DIM));
            detail.setPadding(0, Ui.dp(this, 8), 0, 0);
            row.addView(detail);

            stageBadgeWrap[i] = badge;
            stageBadgeNum[i] = num;
            stageBadgeIcon[i] = icon;
            stageTitle[i] = title;
            stageNote[i] = note;
            stageDetail[i] = detail;
            stageBar[i] = bar;
            stageRow[i] = row;
            Ui.addRow(stagesSec, row);
        }
        LinearLayout.LayoutParams ssp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        col.addView(stagesSec, ssp);

        doneBox = new LinearLayout(this);
        doneBox.setOrientation(LinearLayout.VERTICAL);
        col.addView(doneBox);

        behind(columns[1]);
        cancelBtn = Ui.button(this, 0, getString(R.string.new_cancel_install), Ui.SURFACE, v -> confirmStop());
        cancelBtn.setTextColor(Ui.BAD);
        LinearLayout.LayoutParams cbp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cbp.topMargin = Ui.dp(this, 16);
        col.addView(cancelBtn, cbp);

        render();
    }

    private LinearLayout behindBox;
    private TextView mobileBtn, batteryBtn;

    /** That it needs no one to look, and what helps Android and the device's maker to let it. */
    private void behind(LinearLayout col) {
        behindBox = Ui.card(this);
        behindBox.setPadding(Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16));
        TextView t = Ui.text(this, getString(R.string.inst_background_title), 16, Ui.TEXT);
        t.setTypeface(Ui.medium());
        behindBox.addView(t);
        TextView b = Ui.text(this, getString(R.string.inst_background_note), 14, Ui.DIM);
        b.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 4));
        behindBox.addView(b);
        mobileBtn = behindButton(R.drawable.ic_wifi, R.string.inst_use_mobile, Ui.PRIMARY, v -> {
            Installer.Job j = Installer.job;
            if (j != null) Installer.useMobileData(getApplicationContext(), j);
        });
        batteryBtn = behindButton(R.drawable.ic_bolt, R.string.inst_allow_background, Ui.SELECTED, v -> allowBackground());
        if (Build.MANUFACTURER.toLowerCase(java.util.Locale.ROOT).contains("xiaomi"))
            behindButton(R.drawable.ic_refresh, R.string.inst_allow_autostart, Ui.SELECTED, v -> allowAutostart());
        behindButton(R.drawable.ic_home, R.string.inst_background, Ui.SELECTED, v -> leave());
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = currentPage.wide() ? 0 : Ui.dp(this, 12);
        col.addView(behindBox, p);
    }

    private TextView behindButton(int icon, int words, int fill, View.OnClickListener click) {
        TextView b = Ui.button(this, icon, getString(words), fill, click);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = Ui.dp(this, 8);
        behindBox.addView(b, p);
        return b;
    }

    /** Android's own question: with a yes it also lets the install start again by itself after its process was ended. */
    private void allowBackground() {
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:" + getPackageName())));
        } catch (RuntimeException e) {
            appInfo();
        }
    }

    /** Xiaomi's list of the apps that may start by themselves: it ends the others when they are swiped away. */
    private void allowAutostart() {
        try {
            startActivity(new Intent().setClassName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"));
        } catch (RuntimeException e) {
            appInfo();
        }
    }

    private void appInfo() {
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + getPackageName())));
        } catch (RuntimeException ignored) {
        }
    }

    /** The install goes on without this screen. */
    private void leave() {
        if (isTaskRoot()) startActivity(new Intent(this, HomeActivity.class));
        finish();
    }

    private final Runnable tick = this::render;
    private boolean doneShown;

    private void render() {
        Installer.Job j = Installer.job;
        if (j == null || stageRow == null) return;
        int cur = j.finished && j.ok ? STAGES : j.stage;
        for (int i = 0; i < STAGES; i++) {
            boolean done = i < cur || (i == ST_DOWNLOAD && j.local), now = i == cur && !j.finished;
            boolean failedHere = j.finished && !j.ok && i == j.stage;

            stageBadgeWrap[i].setBackground(Ui.round(
                failedHere ? Ui.BAD : now ? Ui.PRIMARY : done ? Ui.SELECTED : Ui.CARD_ALT, Ui.FULL));
            if (done || failedHere) {
                stageBadgeNum[i].setVisibility(View.GONE);
                stageBadgeIcon[i].setVisibility(View.VISIBLE);
                stageBadgeIcon[i].setImageResource(done ? R.drawable.ic_check : R.drawable.ic_warning);
                stageBadgeIcon[i].setColorFilter(done ? Ui.ON_SELECTED : Ui.SURFACE);
            } else {
                stageBadgeIcon[i].setVisibility(View.GONE);
                stageBadgeNum[i].setVisibility(View.VISIBLE);
                stageBadgeNum[i].setText(String.valueOf(i + 1));
                stageBadgeNum[i].setTextColor(now ? Ui.ON_PRIMARY : Ui.DIM);
            }

            if ((done || failedHere) && j.stageStart[i] != 0) { // how long it took, in place of the estimate
                long end = j.finished ? j.ended : System.currentTimeMillis();
                for (int k = STAGES - 1; k > i; k--) if (j.stageStart[k] != 0) end = j.stageStart[k];
                stageNote[i].setText(getString(R.string.inst_minutes, Math.max(1, Math.round((end - j.stageStart[i]) / 60000f))));
            }
            stageTitle[i].setTypeface(now ? Ui.medium() : Typeface.DEFAULT);
            stageTitle[i].setTextColor(now || failedHere ? Ui.TEXT : Ui.DIM);
            stageBar[i].setVisibility(now ? View.VISIBLE : View.GONE);
            stageDetail[i].setVisibility(now && !j.detail.isEmpty() ? View.VISIBLE : View.GONE);
            if (now) {
                stageBar[i].setIndeterminate(j.fraction < 0);
                if (j.fraction >= 0) stageBar[i].setProgress((int) (j.fraction * 1000));
                stageDetail[i].setText(j.detail);
                if (j.minutesLeft >= 0) stageNote[i].setText(getString(R.string.stage_left, j.minutesLeft));
            }
        }
        behindBox.setVisibility(j.finished ? View.GONE : View.VISIBLE);
        mobileBtn.setVisibility(j.waiting == Installer.WAIT_WIFI ? View.VISIBLE : View.GONE);
        batteryBtn.setVisibility(getSystemService(android.os.PowerManager.class).isIgnoringBatteryOptimizations(getPackageName()) ? View.GONE : View.VISIBLE);
        // A download needs no screen; writing macOS is faster with one.
        getWindow().getDecorView().setKeepScreenOn(!j.finished && j.stage != ST_DOWNLOAD);
        if (!j.finished) {
            int left = j.minutesLeft >= 0 ? j.minutesLeft : MINUTES[Math.min(j.stage, STAGES - 1)];
            if (j.stage == ST_DOWNLOAD && j.minutesLeft < 0) left = downloadMinutes(j.release);
            for (int i = j.stage + 1; i < STAGES; i++) left += MINUTES[i];
            headline.setText(getString(R.string.inst_headline, j.stage + 1, STAGES, left));
            main.removeCallbacks(tick);
            main.postDelayed(tick, 500);
        } else if (!doneShown) {
            doneShown = true;
            if (cancelBtn != null) cancelBtn.setVisibility(View.GONE);
            if (visible) Machines.installStoppedFile(this).delete(); // read here
            headline.setText(getString(j.ok ? R.string.inst_done : R.string.inst_failed));
            headline.setTextColor(j.ok ? 0xffffffff : 0xffffb0a6); // on the scene's shade
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(0, Ui.dp(this, 16), 0, 0);
            TextView msg = Ui.text(this, j.message, 14, Ui.DIM);
            msg.setPadding(Ui.dp(this, 16), 0, Ui.dp(this, 16), 0);
            box.addView(msg);
            Ui.spacer(box, 16);
            if (j.ok && j.vkTooOld && j.dir != null) {
                box.addView(GpuDrivers.warningCard(this, GpuDrivers.tooOldMessage(this)));
                Ui.spacer(box, 8);
                File macDir = j.dir;
                TextView drivers = Ui.button(this, R.drawable.ic_gpu, getString(R.string.vk_old_choose), Ui.SURFACE,
                    v -> startActivity(new Intent(this, GpuDriversActivity.class).putExtra("dir", macDir.getAbsolutePath())));
                box.addView(drivers, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                Ui.spacer(box, 8);
            }
            if (!j.ok) {
                if (Installer.canRetry(this)) {
                    box.addView(Ui.button(this, R.drawable.ic_refresh, getString(R.string.inst_again), Ui.PRIMARY, v -> afresh(new Intent(this, NewMacActivity.class).putExtra(AGAIN, true))),
                        new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                    Ui.spacer(box, 8);
                }
                TextView logs = Ui.button(this, R.drawable.ic_share, getString(R.string.logs_share_install), Ui.SURFACE,
                    v -> LogShare.share(this, "install.log"));
                box.addView(logs, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                Ui.spacer(box, 8);
            }
            TextView home = Ui.button(this, R.drawable.ic_home, getString(R.string.inst_home), j.ok ? Ui.PRIMARY : Ui.SURFACE, v -> home());
            box.addView(home, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            doneBox.addView(box);
        }
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
        open--;
        // Left for Home another way than by its button: the process has made its machine.
        if (isFinishing() && open == 0 && Installer.job != null && Installer.job.finished) end();
    }

    private void home() {
        if (isTaskRoot()) startActivity(new Intent(this, HomeActivity.class));
        finish();
        end();
    }

    private void end() {
        boolean used = Native.state() != Native.NOT_STARTED;
        Installer.job = null;
        if (used) {
            ExitInfo.mark(this, "back to Home after an installation");
            android.os.Process.killProcess(android.os.Process.myPid());
        }
    }

    private void confirmStop() {
        Installer.Job j = Installer.job;
        if (j == null || j.finished) {
            home();
            return;
        }
        Ui.dialog(this,
            getString(R.string.inst_stop_title),
            getString(R.string.inst_stop_msg),
            getString(R.string.inst_stop), Ui.BAD, () -> {
                Installer.cancel(j);
            },
            getString(R.string.inst_keep_going));
    }

    @Override
    public void onBackPressed() {
        Installer.Job j = Installer.job;
        if (j == null) {
            super.onBackPressed();
            return;
        }
        if (j.finished) {
            home();
            return;
        }
        leave();
    }
}
