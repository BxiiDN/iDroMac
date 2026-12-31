package dev.hayate.android;

import android.content.Context;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Whether this device can run a macOS version, and the settings that fit both. The rules come from what was measured on real
 * devices: a Galaxy Z Fold7 (Hiramasa) and a Xiaomi Pad 6 (iMacPad6); in between they are estimates, and lean to the stable side.
 */
final class Recommend {
    /** Runs; runs, with something to know; first something has to be done; cannot. */
    static final int GOOD = 0, CARE = 1, FIX = 2, NO = 3;

    /** The disk sizes a new Mac can have (GB). */
    static final int[] DISKS = {48, 64, 96, 128};

    final int major;
    int level = GOOD;
    /** Why it is not simply good, the most important first. */
    final List<String> why = new ArrayList<>();
    /** What to change in macOS itself, or null. */
    String tip;

    int ramMb, cpus, diskGb, screen, engine;
    boolean storageMemory, bigCores;

    private Recommend(int major) {
        this.major = major;
    }

    /** Bytes that have to be free to install it. */
    static long needs(Context c, Catalog.Release r) {
        return (r.local(c) != null ? 0 : r.bytes) + r.installedBytes();
    }

    static Recommend of(Context c, DeviceInfo d, Catalog.Release r) {
        Recommend x = settings(c, d, r.major);
        long need = needs(c, r);
        // The disk is a sparse file: its size is only how far the Mac may grow, which should fit what is left.
        long left = (d.freeBytes - need) >> 30;
        x.diskGb = r.major >= 26 ? (left >= 70 ? 96 : 64) : left >= 45 ? 64 : 48;
        x.judge(c, d, r, need);
        return x;
    }

    /** The settings alone, also for a Mac that is installed. */
    static Recommend settings(Context c, DeviceInfo d, int major) {
        Recommend x = new Recommend(major);
        boolean modern = major >= 26 || major == 0; // Liquid Glass, more in the background
        boolean small = d.ramGb <= 8;
        int safe = Machines.safeRamMb(c);
        x.ramMb = small ? safe : Math.max(Math.min(safe, modern ? 6144 : 4096), Math.min(4096, Machines.cautionRamMb(c)));
        x.cpus = Machines.defaultCpus();
        boolean weak = !d.strongGpu() || !d.direct;
        x.screen = weak || small && modern ? Machines.SCREEN_LIGHT : Machines.SCREEN_WIDE;
        x.engine = Machines.ENGINE_FAST;
        x.storageMemory = Machines.storageMemoryByDefault(c);
        x.bigCores = DeviceInfo.littleCoresHurt();
        x.tip = c.getString(modern ? R.string.rec_tip_new : R.string.rec_tip_old);
        return x;
    }

    private void say(int level, String why) {
        if (level > this.level) {
            this.level = level;
            this.why.add(0, why);
        } else this.why.add(why);
    }

    private void judge(Context c, DeviceInfo d, Catalog.Release r, long need) {
        if (!d.lacks.isEmpty()) {
            say(NO, c.getString(R.string.rec_no_cpu, d.lacks));
            return;
        }
        if (d.ramGb < 6) {
            say(NO, c.getString(R.string.rec_no_memory, d.ramGb));
            return;
        }
        if (d.needsDriver()) say(d.adreno() ? FIX : NO, c.getString(d.adreno() ? R.string.rec_fix_driver : R.string.rec_no_driver, GpuDrivers.shortApi(d.gpu)));
        if (d.freeBytes < need) say(FIX, c.getString(R.string.rec_fix_storage, Ui.bytes(need), Ui.bytes(d.freeBytes)));
        if (major >= 26 && d.ramGb <= 8) say(CARE, c.getString(R.string.rec_care_memory, d.ramGb));
        if (!d.direct) say(CARE, c.getString(major >= 26 ? R.string.rec_care_translated_new : R.string.rec_care_translated_old));
        if (!d.adreno()) say(CARE, c.getString(R.string.rec_care_gpu));
        if (major == 12 || major == 14 || major == 15) say(CARE, c.getString(R.string.rec_care_untested));
        else if (major == 13) why.add(c.getString(R.string.rec_note_13));
    }

    /** The version to offer first: a tested one that this device carries well. */
    static Catalog.Release best(Context c, DeviceInfo d, List<Catalog.Series> all) {
        boolean light = d.ramGb <= 8 || !d.direct || !d.strongGpu(); // macOS 13 asks the least of CPU, GPU, memory and storage
        Catalog.Series pick = null;
        for (Catalog.Series s : all) {
            if (light ? s.major == 13 : s.preferred().status() == Catalog.TESTED_OK) {
                pick = s;
                break;
            }
        }
        if (pick == null) for (Catalog.Series s : all) if (pick == null && s.preferred().status() == Catalog.TESTED_OK) pick = s;
        return pick == null && all.isEmpty() ? null : (pick == null ? all.get(0) : pick).preferred();
    }

    /** Gives a Mac these settings; its name, touch and driver stay as they are. */
    void apply(Machines.Mac m) {
        m.ramMb = ramMb;
        m.cpus = cpus;
        m.screen = screen;
        m.engine = engine;
        m.storageMemory = storageMemory;
        m.bigCores = bigCores;
    }

    boolean matches(Machines.Mac m) {
        return m.ramMb == ramMb && m.cpus == cpus && m.screen == screen && m.engine == engine && m.storageMemory == storageMemory
            && (m.bigCores == bigCores || !DeviceInfo.canLeaveLittle());
    }

    static String levelWord(Context c, int level) {
        return c.getString(level == GOOD ? R.string.rec_level_good : level == CARE ? R.string.rec_level_care : level == FIX ? R.string.rec_level_fix : R.string.rec_level_no);
    }

    static Ui.Tone levelTone(int level) {
        return level == GOOD ? Ui.Tone.GREEN : level == CARE ? Ui.Tone.AMBER : level == FIX ? Ui.Tone.BLUE : Ui.Tone.RED;
    }

    /** The settings as rows of a card: what, and its value. {@code disk}: also the size of a new Mac's. */
    void rows(android.app.Activity a, android.widget.LinearLayout card, DeviceInfo d, boolean disk) {
        row(a, card, R.string.settings_macos_memory, Ui.gb(ramMb));
        row(a, card, R.string.settings_macos_cpus, a.getString(R.string.settings_cpus_value, cpus)
            + (bigCores ? " · " + a.getString(R.string.rec_fast_cores) : ""));
        if (disk) row(a, card, R.string.new_disk, diskGb + " GB");
        int[] px = Machines.screenSize(a, screen, false);
        row(a, card, R.string.settings_resolution, px[0] + " × " + px[1]);
        row(a, card, R.string.settings_engine, a.getString(R.string.settings_engine_fast) + " · "
            + a.getString(d.direct ? R.string.rec_engine_direct : R.string.rec_engine_translated));
        row(a, card, R.string.settings_gpu_driver, d.needsDriver() ? a.getString(d.adreno() ? R.string.rec_driver_get : R.string.rec_driver_none)
            : d.driver.isEmpty() ? a.getString(R.string.settings_gpu_system_default) : d.driver);
        row(a, card, R.string.settings_storage_memory, a.getString(storageMemory ? R.string.rec_on : R.string.rec_off));
    }

    private static void row(android.app.Activity a, android.widget.LinearLayout card, int what, String value) {
        Ui.addRow(card, Ui.row(a, a.getString(what), value, Ui.TEXT, null));
    }

    @Override
    public String toString() {
        return String.format(Locale.US, "macOS %d: level %d, %d MB, %d CPUs, %d GB, screen %d, big %b, storage memory %b", major, level, ramMb, cpus, diskGb, screen, bigCores, storageMemory);
    }
}
