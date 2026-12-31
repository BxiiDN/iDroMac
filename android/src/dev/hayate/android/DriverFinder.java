package dev.hayate.android;

import android.content.Context;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Finds the GPU driver that suits this device: tries Android's own, the installed ones and the best known downloads for this GPU
 * (GpuTest), takes the one that draws rightly and costs the least, and sets the Macs up with it and with the settings that suit
 * the device (Recommend). It goes on while its screen is closed, not while a Mac runs: the test needs the whole GPU.
 */
final class DriverFinder {
    /** Downloads tried at most: each is some MB, and one per source is enough to tell them apart. */
    static final int DOWNLOADS = 3;

    /** The search under way or the last one, until the app's process ends; on the main thread. */
    static DriverFinder last;

    /** One driver: what it is called, and what became of it. */
    static final class Try {
        final String id, title;
        final GpuDrivers.OnlineDriver online;
        GpuTest test;
        /** Why it could not be downloaded, or null. */
        String noDownload;

        Try(String id, String title, GpuDrivers.OnlineDriver online) {
            this.id = id;
            this.title = title;
            this.online = online;
        }
    }

    final List<Try> tries = Collections.synchronizedList(new ArrayList<>());
    /** The one being downloaded ({@link #percent} of it) or tested (-1); null: still looking. */
    volatile Try at;
    volatile int percent = -1;
    volatile boolean done, stopped, offline, busy;
    /** After it: the best; whether it was in use before; the Macs set up, and those left alone since they are suspended. */
    volatile Try best;
    volatile boolean kept;
    final List<String> set = new ArrayList<>(), left = new ArrayList<>();
    /** The settings given to the first of them, or null. */
    volatile Recommend settings;

    private final Context c;
    /** This Mac alone, or null: all of them, and those to come. */
    private final java.io.File dir;
    private final List<Machines.Mac> before = new ArrayList<>();
    private String defaultBefore;
    private Runnable changed;
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());

    private DriverFinder(Context c, java.io.File dir) {
        this.c = c.getApplicationContext();
        this.dir = dir;
    }

    /** Whether a Mac runs or is being installed: then not now. Reads files. */
    static boolean busy(Context c) {
        return Machines.running(c) != null || Machines.installing(c) != null;
    }

    static DriverFinder start(Context c, java.io.File dir) {
        if (last != null && !last.done) return last;
        DriverFinder f = last = new DriverFinder(c, dir);
        new Thread(f::run, "idromac-drivers").start();
        return f;
    }

    /** Who shows it; null: nobody any more. */
    void show(Runnable changed) {
        this.changed = changed;
    }

    void stop() {
        stopped = true;
    }

    private void tell() {
        main.post(() -> {
            if (changed != null) changed.run();
        });
    }

    private void run() {
        try {
            look();
        } catch (InterruptedException e) {
            stopped = true;
        } catch (RuntimeException e) {
            android.util.Log.e("drivers", "search", e);
        }
        at = null;
        done = true;
        tell();
    }

    private boolean goOn() {
        if (stopped) return false;
        busy = busy(c);
        return !busy;
    }

    private void look() throws InterruptedException {
        if (!goOn()) return;
        tell();
        GpuDrivers.GpuInfo gpu = GpuDrivers.detectGpu();
        DeviceInfo device = DeviceInfo.read(c);
        List<Machines.Mac> macs = new ArrayList<>();
        for (Machines.Mac m : Machines.all(c)) if (dir == null || m.dir.getAbsolutePath().equals(dir.getAbsolutePath())) macs.add(m);
        String current = macs.isEmpty() ? GpuDrivers.resolve(c, "") : macs.get(0).gpuDriverId;
        if (current == null || current.isEmpty()) current = GpuDrivers.SYSTEM;

        if (!GpuDrivers.tooOld(c)) tries.add(new Try(GpuDrivers.SYSTEM, c.getString(R.string.settings_gpu_system_default), null));
        List<GpuDrivers.InstalledDriver> had = GpuDrivers.listInstalled(c);
        for (GpuDrivers.InstalledDriver d : had) tries.add(new Try(d.id, d.displayTitle(), null));
        try {
            for (GpuDrivers.OnlineDriver d : choose(GpuDrivers.fetchOnlineCatalog(c, gpu, false), had)) tries.add(new Try(d.id, d.title, d));
        } catch (java.io.IOException e) {
            offline = true;
        }
        pin();
        int major = macs.isEmpty() ? 0 : Catalog.majorOf(macs.get(0).osName());
        int[] size = Machines.screenSize(c, Recommend.settings(c, device, major).screen, false);
        List<GpuTest> tests = new ArrayList<>();
        for (Try t : new ArrayList<>(tries)) {
            if (!goOn()) break;
            at = t;
            if (t.online != null) {
                percent = 0;
                tell();
                try {
                    GpuDrivers.downloadAndInstall(c, t.online, p -> {
                        percent = p;
                        tell();
                    });
                } catch (java.io.IOException e) {
                    t.noDownload = String.valueOf(e.getMessage());
                    continue;
                }
                if (!goOn()) break;
            }
            percent = -1;
            tell();
            t.test = GpuTest.run(c, t.id, size);
            tests.add(t.test);
        }
        boolean all = goOn();
        GpuTest b = all ? GpuTest.best(tests, current) : null;
        for (Try t : tries) if (b != null && t.id.equals(b.id)) best = t;
        tidy(tests, b);
        if (best == null || !goOn()) return;
        kept = b.id.equals(current);
        setUp(device, macs);
    }

    /** A Mac that names no driver takes the first one installed (GpuDrivers.resolve): it names it now, or a download would replace it. */
    private void pin() {
        for (Machines.Mac m : Machines.all(c)) if (!m.gpuDriverId.isEmpty()) Machines.save(c, m);
        String d = GpuDrivers.resolve(c, "");
        if (!d.isEmpty()) GpuDrivers.setDefault(c, d);
    }

    /** The downloads worth a try: the ones that fit this GPU, of different makers first, whose contents GitHub vouches for. */
    static List<GpuDrivers.OnlineDriver> choose(List<GpuDrivers.OnlineDriver> all, List<GpuDrivers.InstalledDriver> had) {
        List<GpuDrivers.OnlineDriver> out = new ArrayList<>();
        java.util.Set<String> have = new java.util.HashSet<>(), repos = new java.util.HashSet<>();
        for (GpuDrivers.InstalledDriver d : had) have.add(d.id);
        for (int round = 0; round < 2; round++)
            for (GpuDrivers.OnlineDriver d : all) {
                if (out.size() >= DOWNLOADS || !d.recommended || d.sha256.isEmpty() || have.contains(d.id) || out.contains(d)) continue;
                if (round == 0 && !repos.add(d.repo)) continue;
                out.add(d);
            }
        return out;
    }

    /** Of what was downloaded for the test, the best stays, and the next best, to fall back on (GpuTest.afterCrash); none
        where nothing was found. */
    private void tidy(List<GpuTest> tests, GpuTest best) {
        List<GpuTest> good = new ArrayList<>();
        for (GpuTest t : tests) if (t.ok && t != best) good.add(t);
        good.sort((a, b) -> Long.compare(a.cost(), b.cost()));
        String spare = best == null || good.isEmpty() ? "" : good.get(0).id;
        for (Try t : tries)
            if (t.online != null && !(best != null && t.id.equals(best.id)) && !t.id.equals(spare)) GpuDrivers.deleteDriver(c, t.id);
    }

    private void setUp(DeviceInfo device, List<Machines.Mac> macs) {
        defaultBefore = GpuDrivers.chosenDefault(c);
        if (dir == null || macs.isEmpty()) GpuDrivers.setDefault(c, best.id);
        for (Machines.Mac m : macs) {
            // What a suspended Mac's memory holds was made for its driver, processors and memory.
            if (m.suspended()) {
                left.add(m.name);
                continue;
            }
            before.add(Machines.load(c, m.dir));
            Recommend r = Recommend.settings(c, device, Catalog.majorOf(m.osName()));
            r.apply(m);
            m.gpuDriverId = best.id;
            Machines.save(c, m);
            set.add(m.name);
            if (settings == null) settings = r;
        }
        if (settings == null) settings = Recommend.settings(c, device, 0);
    }

    boolean canUndo() {
        return defaultBefore != null;
    }

    /** The drivers and settings as they were. */
    void undo() {
        for (Machines.Mac m : before) if (m.dir.exists()) Machines.save(c, m);
        GpuDrivers.setDefault(c, defaultBefore);
        defaultBefore = null;
        last = null;
    }

    static String nameOf(Context c, String id) {
        GpuDrivers.InstalledDriver d = GpuDrivers.findInstalled(c, id);
        return d != null ? d.displayTitle() : c.getString(R.string.settings_gpu_system_default);
    }
}
