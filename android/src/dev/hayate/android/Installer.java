package dev.hayate.android;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Properties;

/**
 * Makes a new Mac: the restore image is downloaded from Apple, the boot ROM fetched, the Mac's files made, and macOS restored
 * on it over DFU/USB (Henge's installer, linked into libhayate.so). It runs in the Macs' process, and needs no screen:
 * {@link MacService} keeps the process in front, {@link NewMacActivity} only shows how far it is.
 *
 * What was asked is kept in a file, so that an install goes on after its process ended: the download from where it was, the
 * restore (which cannot be taken up half way) once more from the start. The connection may come and go as it likes.
 */
final class Installer {
    /** The stages, in order. */
    static final int ST_DOWNLOAD = 0, ST_PREPARE = 1, ST_WRITE = 2, ST_FINISH = 3, STAGES = 4;
    /** What a download waits for. */
    static final int WAIT_NONE = 0, WAIT_NET = 1, WAIT_WIFI = 2, WAIT_SPACE = 3;
    /** {@link #stage(Context)}: how far the kept install is. */
    static final String DOWNLOADING = "download", RESTORING = "restore", FAILED = "failed";

    /** An install in this process: its thread writes, the screen reads twice a second. */
    static final class Job {
        final Catalog.Release release;
        final String name;
        final boolean local;
        volatile int stage = ST_DOWNLOAD;
        volatile double fraction = -1;
        volatile String detail = "";
        volatile int minutesLeft = -1;
        volatile int waiting = WAIT_NONE;
        volatile boolean cancelled, finished, ok;
        /** It may only download, for now: no foreground service keeps this process (InstallJob). */
        volatile boolean limited;
        /** Android takes its time back: stop here, to go on later. */
        volatile boolean paused;
        /** Mobile data is fine. */
        volatile boolean metered;
        volatile String message = "";
        /** The new Mac's folder, and whether the phone's own driver can't draw it (known at the end). */
        volatile File dir;
        volatile boolean vkTooOld;
        final long[] stageStart = new long[STAGES];
        volatile long ended;
        int ramMb, diskGb = 48, tries;
        boolean keepImage, recommended;

        Job(Catalog.Release release, String name, boolean local) {
            this.release = release;
            this.name = name;
            this.local = local;
        }

        void at(int stage, double fraction, String detail, int minutesLeft) {
            if (stage != this.stage || stageStart[stage] == 0) stageStart[stage] = System.currentTimeMillis();
            this.stage = stage;
            this.fraction = fraction;
            this.detail = detail;
            this.minutesLeft = minutesLeft;
        }

        /** Sleeps, unless something changes ({@link #wake}). */
        synchronized void rest(long ms) throws InterruptedException {
            if (!cancelled && !paused) wait(ms);
        }

        synchronized void wake() {
            notifyAll();
        }
    }

    static volatile Job job;
    /** Debug builds: the engine's variables, and an install as on a phone that never had a Mac. */
    static String debugEnv;
    static boolean debugFresh;
    /** Tests: how long the first pause after a failure is, ms (it doubles, up to 20 times this). */
    static long pause = 3000;

    private Installer() {}

    // ---- What is kept of it ----

    private static File kept(Context c) {
        return new File(c.getFilesDir(), "install-job");
    }

    /** How far it is, for the app's other process: a line of words. */
    private static File nowFile(Context c) {
        return new File(c.getFilesDir(), "install-now");
    }

    private static Properties read(Context c) {
        Properties p = new Properties();
        try (InputStream in = new FileInputStream(kept(c))) {
            p.load(in);
        } catch (IOException | IllegalArgumentException e) {
            return new Properties();
        }
        return p;
    }

    /** Whole or not at all: the file is read by both processes, and after a crash. */
    private static void write(Context c, Properties p) {
        File f = kept(c), t = new File(f.getPath() + ".new");
        try (FileOutputStream out = new FileOutputStream(t)) {
            p.store(out, null);
            out.getFD().sync();
        } catch (IOException e) {
            t.delete();
            return;
        }
        t.renameTo(f);
    }

    private static void put(Context c, String key, String value) {
        Properties p = read(c);
        if (p.isEmpty()) return;
        p.setProperty(key, value);
        write(c, p);
    }

    /** {@link #DOWNLOADING}, {@link #RESTORING} or {@link #FAILED}, or null: nothing is kept. */
    static String stage(Context c) {
        return read(c).getProperty("stage");
    }

    /** Whether an install is under way and goes on by itself, also when its process has ended. */
    static boolean pending(Context c) {
        Properties p = read(c);
        String s = p.getProperty("stage");
        return DOWNLOADING.equals(s) || RESTORING.equals(s) && number(p, "tries") < 1;
    }

    /** Whether the last install failed and can be tried again as it was asked for. */
    static boolean canRetry(Context c) {
        return !pending(c) && release(read(c)) != null;
    }

    /** The new Mac's name, or null. */
    static String name(Context c) {
        return read(c).getProperty("name");
    }

    /** Where it stands, in words ("" when nobody said). */
    static String now(Context c) {
        try {
            return new String(Files.readAllBytes(nowFile(c).toPath()), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    static void say(Context c, String words) {
        try {
            Files.write(nowFile(c).toPath(), words.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
    }

    static void forget(Context c) {
        kept(c).delete();
        nowFile(c).delete();
        InstallJob.cancel(c);
    }

    private static long number(Properties p, String key) {
        try {
            return Long.parseLong(p.getProperty(key, "0"));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static Catalog.Release release(Properties p) {
        String version = p.getProperty("version"), build = p.getProperty("build"), url = p.getProperty("url");
        return version == null || build == null || url == null || number(p, "bytes") <= 0 ? null : new Catalog.Release(version, build, url, number(p, "bytes"));
    }

    // ---- Starting, going on ----

    /** Starts a new install. From a screen of the app: Android lets only those start the service. */
    static synchronized void start(Context c, Job j) {
        Context app = c.getApplicationContext();
        j.stageStart[j.local ? ST_PREPARE : ST_DOWNLOAD] = System.currentTimeMillis();
        if (j.local) j.stage = ST_PREPARE;
        j.metered = onMetered(app);
        Properties p = new Properties();
        p.setProperty("stage", DOWNLOADING);
        p.setProperty("version", j.release.version);
        p.setProperty("build", j.release.build);
        p.setProperty("url", j.release.url);
        p.setProperty("bytes", String.valueOf(j.release.bytes));
        p.setProperty("name", j.name);
        p.setProperty("ram", String.valueOf(j.ramMb));
        p.setProperty("disk", String.valueOf(j.diskGb));
        p.setProperty("keep", String.valueOf(j.keepImage));
        p.setProperty("recommended", String.valueOf(j.recommended));
        p.setProperty("metered", String.valueOf(j.metered));
        j.dir = Machines.newDir(app, j.name);
        p.setProperty("dir", j.dir.getAbsolutePath());
        write(app, p);
        mark(app, j.dir);
        Machines.installStoppedFile(app).delete();
        nowFile(app).delete();
        try { /* a new log: what was asked, then each step; a failure before the engine starts is in it too */
            Files.write(new File(app.getFilesDir(), "install.log").toPath(), ("iDroMac install: " + j.release.name() + ", " + j.ramMb
                + " MB RAM, " + j.diskGb + " GB disk, " + new java.util.Date() + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
        if (!j.local) RestoreImages.noteDownload(app, j.release.build, j.keepImage);
        run(app, j);
        InstallJob.keep(app);
    }

    /** Goes on with the install that is kept, if there is one and it does not run already. */
    static synchronized Job resume(Context c, boolean limited) {
        if (job != null) {
            if (!limited) job.limited = false;
            return job.finished ? null : job;
        }
        Context app = c.getApplicationContext();
        if (!pending(app)) return null;
        Properties p = read(app);
        Catalog.Release r = release(p);
        if (r == null) {
            forget(app);
            return null;
        }
        boolean again = RESTORING.equals(p.getProperty("stage"));
        if (again && limited) return null; // the restore needs the service
        Job j = asked(app, p, r);
        j.metered = Boolean.parseBoolean(p.getProperty("metered"));
        j.limited = limited;
        j.tries = again ? 1 : 0;
        String dir = p.getProperty("dir");
        if (dir != null) j.dir = new File(dir);
        if (again) {
            if (j.dir != null) Machines.forget(app, j.dir); // half a macOS
            p.setProperty("tries", "1");
            p.setProperty("stage", DOWNLOADING);
            write(app, p);
        }
        String boot = p.getProperty("boot");
        if (boot != null && !boot.equals(boot(app))) shorten(j.release.file(app), number(p, "synced"));
        logLine(app, "idromac: going on after the process ended" + (again ? " while macOS was being written: once more" : "") + (limited ? " (without the service)" : "")
            + ", " + new java.util.Date());
        run(app, j);
        return j;
    }

    /** The job for the same install once more, after it failed; null when nothing is kept. */
    static Job again(Context c) {
        Properties p = read(c);
        Catalog.Release r = release(p);
        return r == null ? null : asked(c, p, r);
    }

    private static Job asked(Context c, Properties p, Catalog.Release r) {
        Job j = new Job(r, p.getProperty("name", "Mac"), r.local(c) != null);
        j.ramMb = (int) number(p, "ram");
        if (j.ramMb < 1024) j.ramMb = Machines.defaultRamMb(c);
        j.diskGb = (int) Math.max(48, number(p, "disk"));
        j.keepImage = Boolean.parseBoolean(p.getProperty("keep"));
        j.recommended = Boolean.parseBoolean(p.getProperty("recommended"));
        return j;
    }

    private static void run(Context app, Job j) {
        job = j;
        new Thread(() -> install(app, j), "idromac-install").start();
        Handler main = new Handler(Looper.getMainLooper());
        main.post(new Runnable() { // Home and the notification say how far it is
            @Override
            public void run() {
                if (j.finished || job != j) return;
                say(app, j.release.name() + "\n" + j.detail);
                if (!j.limited) MacService.progress(app, j);
                main.postDelayed(this, 2000);
            }
        });
    }

    /** Names the new Mac's folder for {@link Machines#installing}. */
    private static void mark(Context c, File dir) {
        try {
            Files.write(Machines.installingFile(c).toPath(), dir.getAbsolutePath().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            android.util.Log.w("hayate", "installing: " + e);
        }
    }

    /** From the app's other process, with a screen of it in front: an install whose process ended goes on. */
    static void wake(Context c) {
        if (pending(c)) MacService.startInstall(c, name(c));
    }

    /** Which start of the device this is. */
    private static String boot(Context c) {
        return String.valueOf(android.provider.Settings.Global.getInt(c.getContentResolver(), android.provider.Settings.Global.BOOT_COUNT, 0));
    }

    /** After a restart of the device: what was not surely on the disk before it is downloaded again. */
    private static void shorten(File image, long synced) {
        File part = new File(image.getPath() + ".part");
        if (part.length() <= synced) return;
        try (RandomAccessFile f = new RandomAccessFile(part, "rw")) {
            f.setLength(synced);
        } catch (IOException ignored) {
        }
    }

    static void useMobileData(Context c, Job j) {
        j.metered = true;
        put(c, "metered", "true");
        j.wake();
    }

    static void cancel(Job j) {
        j.cancelled = true;
        j.wake();
        if (Native.running()) Native.stop();
    }

    // ---- The connection ----

    private static NetworkCapabilities network(Context c) {
        ConnectivityManager m = c.getSystemService(ConnectivityManager.class);
        Network n = m == null ? null : m.getActiveNetwork();
        NetworkCapabilities caps = n == null ? null : m.getNetworkCapabilities(n);
        return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ? caps : null;
    }

    private static boolean onMetered(Context c) {
        NetworkCapabilities n = network(c);
        return n != null && !n.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
    }

    /** There is a connection, and one that this download may use. */
    static boolean mayUse(Context c, Job j) {
        NetworkCapabilities n = network(c);
        return n != null && (j.metered || n.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED));
    }

    /** What keeps the device awake while it works, so that a dark screen changes nothing. */
    private static final class Awake {
        private final PowerManager.WakeLock cpu;
        private final WifiManager.WifiLock wifi;

        @SuppressWarnings("deprecation") // the mode for a screen that is off
        Awake(Context c) {
            cpu = c.getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "iDroMac:install");
            cpu.setReferenceCounted(false);
            WifiManager w = c.getSystemService(WifiManager.class);
            wifi = w == null ? null : w.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "iDroMac:install");
            if (wifi != null) wifi.setReferenceCounted(false);
        }

        void on(boolean on) {
            try {
                if (on && !cpu.isHeld()) cpu.acquire();
                if (!on && cpu.isHeld()) cpu.release();
                if (wifi != null && on != wifi.isHeld()) {
                    if (on) wifi.acquire();
                    else wifi.release();
                }
            } catch (RuntimeException e) {
                android.util.Log.w("hayate", "wake lock: " + e);
            }
        }
    }

    /** The install stops here for now; what there is stays. */
    private static final class Paused extends Exception {
    }

    /** The server does not have it, or will not give it. */
    static final class Refused extends IOException {
        Refused(String s) {
            super(s);
        }
    }

    private static void check(Context c, Job j) throws Exception {
        if (j.cancelled) throw new Exception(c.getString(R.string.err_cancelled));
        if (j.paused) throw new Paused();
    }

    /** Returns once there is a connection that may be used, however long that takes. */
    private static void awaitNetwork(Context c, Job j, Awake awake) throws Exception {
        long since = System.currentTimeMillis();
        int was = WAIT_NONE;
        while (true) {
            check(c, j);
            NetworkCapabilities n = network(c);
            int wait = n == null ? WAIT_NET : !j.metered && !n.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ? WAIT_WIFI : WAIT_NONE;
            if (wait != was) logLine(c, "idromac: " + (wait == WAIT_NET ? "no connection: waiting" : wait == WAIT_WIFI ? "only mobile data: waiting for Wi-Fi" : "the connection is back") + ", " + new java.util.Date());
            was = wait;
            j.waiting = wait;
            if (wait == WAIT_NONE) {
                awake.on(true);
                return;
            }
            j.at(j.stage, j.fraction, c.getString(wait == WAIT_NET ? R.string.inst_wait_net : R.string.inst_wait_wifi), -1);
            // Long without one: the device may sleep. Its return, or InstallJob every quarter of an hour, goes on.
            if (System.currentTimeMillis() - since > 20 * 60_000) awake.on(false);
            j.rest(Math.min(5000, 5 * pause));
        }
    }

    /** Returns once that much is free. */
    private static void awaitSpace(Context c, Job j, long bytes) throws Exception {
        while (c.getFilesDir().getUsableSpace() < bytes) {
            check(c, j);
            j.waiting = WAIT_SPACE;
            j.at(j.stage, j.fraction, c.getString(R.string.inst_wait_space, Ui.bytes(bytes - c.getFilesDir().getUsableSpace())), -1);
            j.rest(Math.min(5000, 5 * pause));
        }
        j.waiting = WAIT_NONE;
    }

    // ---- The download ----

    /** Gives up only when the server says no again and again: a lost connection is waited for. */
    private static File download(Context c, Job j, Awake awake) throws Exception {
        File dest = j.release.file(c), part = new File(dest.getPath() + ".part");
        int idle = 0, refused = 0;
        Lines lines = new Lines();
        while (true) {
            awaitNetwork(c, j, awake);
            long before = part.length() + lines.waiting();
            String why;
            try {
                fetch(c, j, part, lines);
                if (!part.renameTo(dest)) throw new Exception(c.getString(R.string.err_keep_download));
                return dest;
            } catch (Refused e) {
                why = e.getMessage();
                if (++refused >= 8) throw new Exception(why);
            } catch (IOException | SecurityException e) {
                why = e.getMessage() != null ? e.getMessage() : e.toString();
            }
            check(c, j);
            if (part.length() + lines.waiting() > before) idle = refused = 0;
            else idle++;
            logLine(c, "idromac: the download stopped at " + (part.length() >> 20) + " MB (" + why + "): going on, " + new java.util.Date());
            if (c.getFilesDir().getUsableSpace() < 64 << 20) awaitSpace(c, j, 512 << 20);
            j.at(ST_DOWNLOAD, j.fraction, c.getString(R.string.inst_resuming, why), -1);
            j.rest(pause * Math.min(20, 1L << Math.min(idle, 5)));
        }
    }

    /** Asks for a part of the image, up to {@code to} (exclusive). */
    static HttpURLConnection ask(Job j, long from, long to) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(j.release.url).openConnection();
        h.setConnectTimeout(30_000);
        h.setReadTimeout(45_000);
        h.setRequestProperty("Accept-Encoding", "identity");
        h.setRequestProperty("Range", "bytes=" + from + "-" + (to - 1));
        return h;
    }

    static IOException unwanted(Context c, int code) {
        String s = c.getString(R.string.err_server, code);
        return code >= 400 && code < 500 && code != 408 && code != 425 && code != 429 ? new Refused(s) : new IOException(s);
    }

    /** Asks for what is missing and appends it; returns when the file is whole. */
    private static void fetch(Context c, Job j, File part, Lines lines) throws Exception {
        try (RandomAccessFile out = new RandomAccessFile(part, "rw")) {
            Progress p = new Progress(c, j, out);
            out.seek(p.have);
            if (lines.fits(p.have)) while (lines.ready() > 0) p.add(lines.next(out::write), 0); // what came before the last connection was lost
            HttpURLConnection h = ask(j, p.have, lines.endAt(p.have));
            boolean many = false;
            try {
                int code = h.getResponseCode();
                String range = h.getHeaderField("Content-Range"); // "bytes 5-9/10", or "bytes */10" with 416
                long whole = -1;
                if (range != null) try {
                    whole = Long.parseLong(range.substring(range.lastIndexOf('/') + 1).trim());
                } catch (NumberFormatException ignored) {
                }
                if (code == 416) {
                    if (whole < 0 || p.have == whole) return;
                    if (p.have > whole) shortenTo(part, 0); // not a part of this image
                    throw new IOException("416");
                }
                if (code != 200 && code != 206) throw unwanted(c, code);
                if (code == 206) {
                    if (range == null || !range.startsWith("bytes " + p.have + "-") || whole <= p.have) throw new IOException("Content-Range " + range);
                    many = true;
                    p.begin(whole);
                    lines.begin(c, j, p.have, whole, h);
                    try {
                        while (p.have < whole) {
                            check(c, j);
                            p.add(lines.next(out::write), lines.waiting());
                        }
                    } finally {
                        lines.end();
                    }
                } else {
                    long total = h.getContentLengthLong();
                    if (total > 0 && total < j.release.bytes / 2) throw new IOException("a page of " + total + " bytes, not macOS"); // a hotel's sign-in page
                    if (total <= 0) total = j.release.bytes;
                    p.begin(total);
                    try (InputStream in = h.getInputStream()) {
                        byte[] buf = new byte[1 << 20];
                        long skip = p.have; // the whole file again: what is here already is read past, not thrown away
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            check(c, j);
                            int from = (int) Math.min(skip, n);
                            skip -= from;
                            out.write(buf, from, n - from);
                            p.add(n - from, 0);
                        }
                    }
                    if (p.have < total) throw new IOException("the connection ended early");
                }
                out.getFD().sync();
            } finally {
                if (!many) h.disconnect();
            }
        }
    }

    /** How long the file is, what of it is surely on the disk, and what the screen says. */
    private static final class Progress {
        final Context c;
        final Job j;
        final RandomAccessFile out;
        long have, synced, total, last, startBytes, t0;

        Progress(Context c, Job j, RandomAccessFile out) throws IOException {
            this.c = c;
            this.j = j;
            this.out = out;
            have = synced = out.length();
        }

        void begin(long total) {
            this.total = total;
            startBytes = -1;
        }

        /** So many more bytes are in the file, and so many wait for their turn. */
        void add(int n, long waiting) throws IOException {
            have += n;
            if (have - synced >= 256 << 20) {
                out.getFD().sync();
                synced = have;
                Properties p = read(c);
                if (!p.isEmpty()) {
                    p.setProperty("synced", String.valueOf(synced));
                    p.setProperty("boot", boot(c));
                    write(c, p);
                }
            }
            if (total <= 0) return;
            long now = System.currentTimeMillis(), here = have + waiting;
            if (startBytes < 0) {
                startBytes = here;
                t0 = now;
            }
            if (now - last <= 400) return;
            double mbps = (here - startBytes) / 1048576.0 / Math.max(0.001, (now - t0) / 1000.0);
            int left = (int) Math.ceil((total - here) / 1048576.0 / Math.max(0.1, mbps) / 60);
            j.at(ST_DOWNLOAD, here / (double) total, c.getString(R.string.inst_download_detail, Ui.bytes(here), Ui.bytes(total),
                String.format(java.util.Locale.US, "%.1f", mbps)), left);
            last = now;
            if (now - t0 > 60_000) { // the speed of the last minute, not of an hour ago
                t0 = now - 30_000;
                startBytes = here - (long) (mbps * 1048576 * 30);
            }
        }
    }

    private static void shortenTo(File f, long length) throws IOException {
        try (RandomAccessFile r = new RandomAccessFile(f, "rw")) {
            r.setLength(length);
        }
    }

    private static File rom(Context c, Job j, Awake awake) throws Exception {
        File own = new File(c.getFilesDir(), Machines.ROM);
        if (own.length() > 100_000 && !debugFresh) return own;
        if (!debugFresh) for (Machines.Mac m : Machines.all(c)) {
            File r = new File(m.dir, Machines.ROM);
            if (r.canRead() && r.length() > 100_000) {
                Files.copy(r.toPath(), own.toPath(), StandardCopyOption.REPLACE_EXISTING);
                return own;
            }
        }
        for (int attempt = 1; ; attempt++) {
            awaitNetwork(c, j, awake);
            if (Native.fetchRom(own.getPath())) return own;
            if (attempt >= 8) throw new Exception(c.getString(R.string.err_rom));
            j.rest(pause * attempt);
        }
    }

    // ---- The install ----

    private static int stageOf(int step) {
        if (step <= 1) return ST_PREPARE;
        if (step <= 3) return ST_WRITE;
        return ST_FINISH;
    }

    private static String stepName(Context c, int step) {
        switch (step) {
            case 0: return c.getString(R.string.inst_step_finding);
            case 1: return c.getString(R.string.inst_step_starting);
            case 2: return c.getString(R.string.inst_step_writing);
            case 3: return c.getString(R.string.inst_step_checking);
            case 4: return c.getString(R.string.inst_step_firmware);
            case 6:
            case 7: return c.getString(R.string.inst_step_system);
            default: return c.getString(R.string.inst_step_other);
        }
    }

    /** A line in install.log (the engine appends its own after the app's). */
    static void logLine(Context c, String line) {
        try (FileOutputStream out = new FileOutputStream(new File(c.getFilesDir(), "install.log"), true)) {
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    /** The last line of install.log that says what went wrong ("ERROR: ..." from the restore), or "". */
    private static String lastError(Context c) {
        File log = new File(c.getFilesDir(), "install.log");
        String found = "";
        try (RandomAccessFile in = new RandomAccessFile(log, "r")) {
            long len = in.length(), start = Math.max(0, len - (256 << 10));
            byte[] b = new byte[(int) (len - start)];
            in.seek(start);
            in.readFully(b);
            for (String line : new String(b, StandardCharsets.UTF_8).split("\n")) {
                String t = line.trim();
                if (t.startsWith("ERROR") || t.contains("error:") || t.startsWith("hengevm: signal")) found = t;
            }
        } catch (Exception ignored) {
        }
        return found.length() > 300 ? found.substring(0, 300) + "…" : found;
    }

    private static void install(Context c, Job j) {
        Awake awake = new Awake(c);
        awake.on(true);
        ConnectivityManager net = c.getSystemService(ConnectivityManager.class);
        ConnectivityManager.NetworkCallback changed = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network n) {
                j.wake();
            }

            @Override
            public void onCapabilitiesChanged(Network n, NetworkCapabilities caps) {
                if (j.waiting == WAIT_WIFI) j.wake();
            }
        };
        try {
            net.registerDefaultNetworkCallback(changed);
        } catch (RuntimeException e) {
            changed = null; // it looks every few seconds anyway
        }
        try {
            work(c, j, awake);
        } catch (Paused e) {
            logLine(c, "idromac: paused, " + new java.util.Date());
            synchronized (Installer.class) {
                j.finished = true;
                job = null;
            }
        } catch (Throwable e) {
            if (onceMore(c, j)) {
                logLine(c, "idromac: the install failed: " + e + "\nidromac: once more, " + new java.util.Date());
                if (Native.running()) Native.stop();
                InstallJob.soon(c);
                ExitInfo.mark(c, "installing once more");
                android.os.Process.killProcess(android.os.Process.myPid()); // MacService is started again, and finds it
            }
            failed(c, j, e);
        } finally {
            if (changed != null) try {
                net.unregisterNetworkCallback(changed);
            } catch (RuntimeException ignored) {
            }
            awake.on(false);
        }
        InstallJob.done();
        if (j.ended != 0) MacService.ended(c, j);
        else if (MacService.installs) resume(c, false); // the service came while it was stopping
    }

    /** Nobody looks, and macOS could not be written: the image is here, so a second try costs only time. */
    private static boolean onceMore(Context c, Job j) {
        return !j.cancelled && j.tries == 0 && !NewMacActivity.visible && Native.state() != Native.NOT_STARTED && RESTORING.equals(stage(c)) && pending(c);
    }

    private static void work(Context c, Job j, Awake awake) throws Exception {
        File dir = j.dir;
        if (dir == null) {
            dir = Machines.newDir(c, j.name);
            j.dir = dir;
            put(c, "dir", dir.getAbsolutePath());
        }
        mark(c, dir);
        File ipsw = j.release.local(c);
        boolean downloaded = ipsw == null;
        if (downloaded) ipsw = download(c, j, awake);
        check(c, j);
        logLine(c, "idromac: " + (downloaded ? "downloaded " : "using ") + ipsw.getName() + " (" + (ipsw.length() >> 20) + " MB)");
        j.at(ST_PREPARE, -1, c.getString(R.string.inst_rom_detail), -1);
        File rom = rom(c, j, awake);
        logLine(c, "idromac: boot ROM ready (" + rom.length() + " bytes)");
        if (j.limited) { // the rest takes the memory of a Mac: not without the service
            MacService.readyToGoOn(c, j);
            j.paused = true;
        }
        awaitSpace(c, j, Math.max(1L << 30, j.release.installedBytes() - (2L << 30)));
        awaitNetwork(c, j, awake); // Apple signs each install
        check(c, j);
        j.at(ST_PREPARE, -1, c.getString(R.string.inst_preparing), -1);
        put(c, "stage", RESTORING);
        String err = Native.makeMachine(dir.getPath(), j.diskGb);
        if (err != null) throw new Exception(err);
        Files.copy(rom.toPath(), new File(dir, Machines.ROM).toPath(), StandardCopyOption.REPLACE_EXISTING);
        Machines.Mac mac = Machines.load(c, dir);
        mac.name = j.name;
        if (j.recommended) Recommend.of(c, DeviceInfo.read(c), j.release).apply(mac);
        else mac.bigCores = DeviceInfo.littleCoresHurt();
        mac.ramMb = j.ramMb;
        Machines.save(c, mac);
        File log = new File(c.getFilesDir(), "install.log");
        // The restore always gets 4 GB, whatever the Mac will run with: with less, iBootStage2
        // panics while the restore ramdisk (512 MB) is loaded (issue #1: 2560 MB on a Pad 6).
        // Henge never runs a Mac with less than 4 GB either. Guest RAM is a memfd the guest fills
        // as it goes, so this costs only what the restore touches.
        int restoreRam = 4096;
        int cpus = Machines.defaultCpus();
        Native.setEnv("HV_AFFINITY=" + Machines.affinity(DeviceInfo.littleCoresHurt()));
        // Storage memory as the new Mac will have it unless chosen (phones with 8 GB or less).
        Native.setEnv(Machines.ramFileEnv(c, Machines.storageMemoryForInstall(c), restoreRam));
        Native.setEnv("HV_DIRECT=0"); // an installation has not been tried with it
        if (debugEnv != null) Native.setEnv(debugEnv);
        err = Native.install(dir.getPath(), ipsw.getPath(), new File(dir, "restore").getPath(), restoreRam, cpus, log.getPath());
        if (err != null) throw new Exception(err);
        int done = Native.installDone(), failed = Native.installFailed();
        while (true) {
            Thread.sleep(1000);
            int step = Native.installStep();
            double p = Native.installProgress();
            if (step == done) break;
            if (step == failed) {
                String why = lastError(c);
                throw new Exception(c.getString(R.string.err_restore_failed) + (why.isEmpty() ? "" : "\n" + why) + "\n" + c.getString(R.string.err_share_log));
            }
            if (j.cancelled) throw new Exception(c.getString(R.string.err_cancelled));
            if (Native.state() != Native.RUNNING) {
                for (int i = 0; i < 90 && Native.installStep() != done; i++) Thread.sleep(1000);
                if (Native.installStep() == done) break;
                String why = Native.stopReason(), last = lastError(c);
                throw new Exception(c.getString(R.string.err_stopped) + (why.isEmpty() ? "" : " (" + why + ")")
                    + (last.isEmpty() ? "" : "\n" + last) + "\n" + c.getString(R.string.err_share_log));
            }
            int stage = stageOf(Math.max(0, step));
            boolean measured = step >= 2 && p > 0.01 && p < 1;
            int left = -1;
            if (stage != j.stage) j.at(stage, -1, "", -1);
            long since = System.currentTimeMillis() - j.stageStart[stage];
            if (measured && step == 2) left = (int) Math.ceil(since * (1 - p) / p / 60000.0);
            int min = (int) (since / 60000);
            j.at(stage, step >= 2 ? p : -1, stepName(c, step)
                + (step >= 2 ? " · " + c.getString(R.string.inst_progress_detail, (int) (p * 100), min) : " · " + c.getString(R.string.inst_minutes, min)), left);
        }
        Files.write(new File(dir, Machines.INSTALLED).toPath(), j.release.name().getBytes(StandardCharsets.UTF_8));
        Machines.setFirstRun(dir, "new");
        Installer.forget(c); // it is a whole Mac from here: nothing may start over
        j.vkTooOld = GpuDrivers.needsDriver(c);
        Machines.deleteTree(new File(dir, "restore"));
        Machines.installingFile(c).delete();
        Native.stop();
        RestoreImages.installed(c, j.release, j.keepImage);
        j.message = c.getString(R.string.inst_done_msg, j.release.name(), j.name);
        j.ok = true;
        j.ended = System.currentTimeMillis();
        j.finished = true;
    }

    private static void failed(Context c, Job j, Throwable e) {
        if (Native.running()) Native.stop();
        java.io.StringWriter trace = new java.io.StringWriter();
        e.printStackTrace(new java.io.PrintWriter(trace));
        logLine(c, "idromac: the install failed: " + trace);
        try { /* what this phone offers the engine, so the shared install log says it without another step */
            logLine(c, "idromac: this phone (Device Check):\n" + Native.diagnose(c.getFilesDir().getPath()));
        } catch (Throwable ignored) {
        }
        j.message = e.getMessage() != null ? e.getMessage() : e.toString();
        if (j.dir != null && !new File(j.dir, Machines.INSTALLED).exists()) Machines.forget(c, j.dir);
        Machines.installingFile(c).delete();
        InstallJob.cancel(c);
        if (j.cancelled) {
            Installer.forget(c);
        } else {
            put(c, "stage", FAILED);
            try { // Home says it, until it was read here or there
                Files.write(Machines.installStoppedFile(c).toPath(), j.message.getBytes(StandardCharsets.UTF_8));
            } catch (IOException ignored) {
            }
        }
        j.ok = false;
        j.ended = System.currentTimeMillis();
        j.finished = true;
    }
}
