package dev.hayate.android;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.os.IBinder;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** What a GPU driver did when it was tried on this device (GpuTestService), kept for this version of Android and of the app. */
final class GpuTest {
    /** How long a driver draws, and after how long without an end it counts as one that hangs. */
    static final int DRAW_MS = 3000;
    private static final int LIMIT_S = 45;
    private static final String KEY = "gpuTest/", CRASHES = "gpuCrashes/";

    /** Android's own is {@link GpuDrivers#SYSTEM}. */
    String id;
    /** Everything was drawn, and right. */
    boolean ok;
    /** The process ended in the middle; it never answered. */
    boolean crashed, hung;
    String device = "", vulkan = "", error = "";
    /** Microseconds: a frame of the test's desktop, half of them and 19 in 20 within it; the CPU time of one; making the pipelines. */
    long median, p95, cpu, compile;
    /** It shows a frame without a copy by the CPU. */
    boolean swapchain;

    /** It drew something else than it had to. */
    boolean wrong() {
        return !ok && error.contains("pixels");
    }

    /** In a few words, for its row. */
    String words(Context c) {
        return ok ? c.getString(R.string.gpu_find_fps, fps()) : c.getString(hung ? R.string.gpu_test_hung : crashed ? R.string.gpu_test_crashed
            : wrong() ? R.string.gpu_test_wrong : R.string.gpu_test_failed);
    }

    /** The test's frames a second. Not the Mac's: there the CPU has macOS to run as well. */
    int fps() {
        return median > 0 ? (int) Math.min(999, 1_000_000 / median) : 0;
    }

    /**
     * What a frame costs, less is better: how long it takes, most of all the slow ones, which are seen as a stutter, and the CPU
     * time, which macOS then does not have.
     */
    long cost() {
        return (median + p95) / 2 + cpu + (swapchain ? 0 : 4000);
    }

    static GpuTest parse(String id, String out) {
        GpuTest t = new GpuTest();
        t.id = id;
        boolean done = false;
        long wrong = -1;
        for (String l : out.split("\n")) {
            int k = l.indexOf('=');
            if (k < 0) continue;
            String v = l.substring(k + 1);
            switch (l.substring(0, k)) {
                case "device": t.device = v; break;
                case "api": t.vulkan = v; break;
                case "error": t.error = v; break;
                case "swapchain": t.swapchain = v.equals("1"); break;
                case "median_us": t.median = number(v); break;
                case "p95_us": t.p95 = number(v); break;
                case "cpu_us": t.cpu = number(v); break;
                case "compile_us": t.compile = number(v); break;
                case "wrong": wrong = number(v); break;
                case "done": done = true; break;
                default: break;
            }
        }
        t.ok = done && wrong == 0 && t.error.isEmpty() && t.median > 0;
        t.crashed = !done && t.error.isEmpty();
        return t;
    }

    private static long number(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * The driver for this device out of those tried: the one whose frames cost the least; the one in use unless another is clearly
     * better (a tenth), since what has worked so far is worth more than a few percent. Null: none is good.
     */
    static GpuTest best(List<GpuTest> all, String current) {
        GpuTest best = null, now = null;
        for (GpuTest t : all) {
            if (!t.ok) continue;
            if (best == null || t.cost() < best.cost()) best = t;
            if (t.id.equals(current)) now = t;
        }
        return now != null && now.cost() * 9 <= best.cost() * 10 ? now : best;
    }

    /** Tries a driver; not on the main thread. {@code size}: of the Mac's screen. */
    static GpuTest run(Context c, String id, int[] size) throws InterruptedException {
        File out = new File(c.getCacheDir(), "gpu-test.txt"), cache = new File(c.getCacheDir(), "gpu-test-cache");
        out.delete();
        Machines.deleteTree(cache); // its pipelines are made anew
        cache.mkdirs();
        Intent in = new Intent(c, GpuTestService.class).putExtra("width", size[0]).putExtra("height", size[1]).putExtra("ms", DRAW_MS)
            .putExtra("out", out.getAbsolutePath()).putExtra("cache", cache.getAbsolutePath())
            .putExtra("driver", GpuDrivers.SYSTEM.equals(id) ? null : GpuDrivers.envForDriver(c, id));
        CountDownLatch end = new CountDownLatch(1);
        ServiceConnection conn = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName n, IBinder b) {
                try {
                    b.linkToDeath(end::countDown, 0);
                } catch (android.os.RemoteException e) { // ended already
                    end.countDown();
                }
            }
            @Override public void onServiceDisconnected(ComponentName n) { end.countDown(); }
            @Override public void onBindingDied(ComponentName n) { end.countDown(); }
        };
        boolean ended = false;
        try {
            if (c.bindService(in, Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT, Runnable::run, conn)) ended = end.await(LIMIT_S, TimeUnit.SECONDS);
        } finally {
            c.unbindService(conn);
            endProcess(c);
        }
        String text = "";
        try {
            text = new String(Files.readAllBytes(out.toPath()), StandardCharsets.UTF_8);
        } catch (IOException ignored) { // it did not get as far as a line
        }
        Machines.deleteTree(cache);
        GpuTest t = parse(id, text);
        t.hung = t.crashed && !ended;
        t.keep(c);
        return t;
    }

    /** The test's process, if it is still there: the next driver needs a new one. */
    private static void endProcess(Context c) throws InterruptedException {
        for (int i = 0; i < 40; i++) {
            int pid = 0;
            List<android.app.ActivityManager.RunningAppProcessInfo> ps = c.getSystemService(android.app.ActivityManager.class).getRunningAppProcesses();
            if (ps != null) for (android.app.ActivityManager.RunningAppProcessInfo p : ps) if (p.processName.endsWith(":gputest")) pid = p.pid;
            if (pid == 0) return;
            android.os.Process.killProcess(pid);
            Thread.sleep(50);
        }
    }

    // ---- Kept ----

    private static String version(Context c) {
        return android.os.Build.FINGERPRINT + "/" + Machines.appUpdated(c);
    }

    private void keep(Context c) {
        try {
            Machines.prefs(c).edit().putString(KEY + id, new JSONObject().put("on", version(c)).put("ok", ok).put("crashed", crashed).put("hung", hung)
                .put("device", device).put("vulkan", vulkan).put("error", error).put("median", median).put("p95", p95).put("cpu", cpu)
                .put("compile", compile).put("swapchain", swapchain).toString()).commit();
        } catch (JSONException ignored) {
        }
    }

    /** What is known of a driver, or null: not tried, or another Android or app since. */
    static GpuTest of(Context c, String id) {
        try {
            JSONObject o = new JSONObject(Machines.prefs(c).getString(KEY + id, "{}"));
            if (!o.optString("on").equals(version(c))) return null;
            GpuTest t = new GpuTest();
            t.id = id;
            t.ok = o.optBoolean("ok");
            t.crashed = o.optBoolean("crashed");
            t.hung = o.optBoolean("hung");
            t.device = o.optString("device");
            t.vulkan = o.optString("vulkan");
            t.error = o.optString("error");
            t.median = o.optLong("median");
            t.p95 = o.optLong("p95");
            t.cpu = o.optLong("cpu");
            t.compile = o.optLong("compile");
            t.swapchain = o.optBoolean("swapchain");
            return t;
        } catch (JSONException e) {
            return null;
        }
    }

    static void forget(Context c, String id) {
        Machines.prefs(c).edit().remove(KEY + id).remove(CRASHES + id).commit();
    }

    // ---- A driver that ends the Mac (MainActivity) ----

    /** So many crashes one after the other, with no session between them that went well, and the Mac gets another driver. */
    static final int TOO_MANY = 2;

    /** The Mac's process crashed while it drew with this driver: which one to use instead, or null to go on with it. */
    static String afterCrash(Context c, String id) {
        SharedPreferences p = Machines.prefs(c);
        if (id == null || id.isEmpty()) id = GpuDrivers.SYSTEM;
        int n = p.getInt(CRASHES + id, 0) + 1;
        p.edit().putInt(CRASHES + id, n).commit();
        if (n < TOO_MANY) return null;
        String other = null;
        long cost = Long.MAX_VALUE;
        List<String> ids = new java.util.ArrayList<>();
        if (!GpuDrivers.tooOld(c)) ids.add(GpuDrivers.SYSTEM);
        for (GpuDrivers.InstalledDriver d : GpuDrivers.listInstalled(c)) ids.add(d.id);
        for (String i : ids) {
            GpuTest t = of(c, i);
            if (i.equals(id) || p.getInt(CRASHES + i, 0) >= TOO_MANY || t == null || !t.ok || t.cost() >= cost) continue;
            other = i;
            cost = t.cost();
        }
        return other;
    }

    /** The Mac has drawn with it for a while: earlier crashes count no more. */
    static void wentWell(Context c, String id) {
        if (id == null || id.isEmpty()) id = GpuDrivers.SYSTEM;
        if (Machines.prefs(c).contains(CRASHES + id)) Machines.prefs(c).edit().remove(CRASHES + id).commit();
    }

    /** It crashed Macs again and again. */
    static boolean troubled(Context c, String id) {
        return Machines.prefs(c).getInt(CRASHES + id, 0) >= TOO_MANY;
    }
}
