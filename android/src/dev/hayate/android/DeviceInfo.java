package dev.hayate.android;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Build;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;

/** What this device offers a Mac: its CPU's cores and instructions, memory, storage, GPU and driver. Read off the main thread. */
final class DeviceInfo {
    /** Another place to read /proc and /sys from (tests). */
    static File root = new File("/");

    /** "Xiaomi 23043RP34G", "SM8250-AC". */
    String name, chip, android;
    /** What macOS cannot do without and this CPU lacks ("FP16, dot product"), or "". */
    String lacks = "";
    /** macOS's programs can run on the CPU itself (pointer authentication, ARMv8.3); otherwise all is translated. */
    boolean direct;
    /** Cores that are no small ones, and the small ones (Cortex-A5xx). */
    int big, little;
    /** "1 × 3.19 GHz, 3 × 2.42 GHz, 4 × 1.80 GHz". */
    String cores = "";
    /** Memory as sold, in GB, then what is there and free now, and the swap (MB). */
    int ramGb;
    long ramMb, freeMb, swapMb;
    /** Bytes free where the Macs are kept. */
    long freeBytes;
    GpuDrivers.GpuInfo gpu;
    /** Android's own Vulkan driver is older than the Mac's screen needs. */
    boolean driverTooOld;
    /** The driver a new Mac draws with: "" for Android's own, else the name of the installed one. */
    String driver = "";

    private DeviceInfo() {}

    static DeviceInfo read(Context c) {
        DeviceInfo d = new DeviceInfo();
        String maker = Build.MANUFACTURER == null || Build.MANUFACTURER.isEmpty() ? "" : Build.MANUFACTURER.substring(0, 1).toUpperCase(Locale.ROOT) + Build.MANUFACTURER.substring(1);
        d.name = Build.MODEL != null && Build.MODEL.toLowerCase(Locale.ROOT).startsWith(maker.toLowerCase(Locale.ROOT)) ? Build.MODEL : (maker + " " + Build.MODEL).trim();
        d.chip = Build.VERSION.SDK_INT >= 31 && !Build.UNKNOWN.equals(Build.SOC_MODEL) ? Build.SOC_MODEL : String.valueOf(Build.HARDWARE);
        d.android = Build.VERSION.RELEASE;
        try {
            d.lacks = Native.cpuLacks();
        } catch (Throwable ignored) { // then Start says it
        }
        Cores k = cores();
        d.direct = Machines.runsDirectly();
        d.big = k.big;
        d.little = k.little;
        d.cores = k.words;
        ActivityManager.MemoryInfo m = new ActivityManager.MemoryInfo();
        c.getSystemService(ActivityManager.class).getMemoryInfo(m);
        d.ramGb = Machines.nominalRamGb(c);
        d.ramMb = m.totalMem >> 20;
        d.freeMb = m.availMem >> 20;
        d.swapMb = meminfoMb("SwapTotal:");
        d.freeBytes = c.getFilesDir().getUsableSpace();
        d.gpu = GpuDrivers.detectGpu();
        d.driverTooOld = GpuDrivers.tooOld(c);
        GpuDrivers.InstalledDriver own = GpuDrivers.findInstalled(c, GpuDrivers.resolve(c, ""));
        d.driver = own != null ? own.displayTitle() : "";
        return d;
    }

    /** No driver that can draw the Mac's screen: Android's own is too old, and no other is installed or chosen. */
    boolean needsDriver() {
        return driverTooOld && driver.isEmpty();
    }

    boolean adreno() {
        return gpu != null && gpu.family != GpuDrivers.GpuFamily.NON_ADRENO;
    }

    /** Fast enough for the full screen size: Adreno 730 and later, with memory for its copies of macOS's pictures. */
    boolean strongGpu() {
        return gpu != null && (gpu.family == GpuDrivers.GpuFamily.ADRENO_8XX || gpu.family == GpuDrivers.GpuFamily.ADRENO_7XX && gpu.adrenoModel >= 730);
    }

    // ---- The CPU's cores ----

    private static final class Cores {
        int big, little;
        String words = "";
        /** The small cores are the ones with the lowest clock, which is how the engine tells them (HV_AFFINITY=5). */
        boolean littleSlowest;
    }

    private static Cores known;

    private static synchronized Cores cores() {
        if (known != null) return known;
        Cores k = new Cores();
        TreeMap<Integer, Integer> clocks = new TreeMap<>(); // MHz: cores
        int maxLittle = 0, minBig = Integer.MAX_VALUE;
        String[] part = new String[64];
        int cpu = -1;
        for (String l : lines("proc/cpuinfo")) {
            int colon = l.indexOf(':');
            if (colon < 0) continue;
            String v = l.substring(colon + 1).trim();
            try {
                if (l.startsWith("processor")) cpu = Integer.parseInt(v);
            } catch (NumberFormatException e) {
                cpu = -1;
            }
            if (l.startsWith("CPU part") && cpu >= 0 && cpu < part.length) part[cpu] = v.toLowerCase(Locale.ROOT);
        }
        for (int i = 0; i < part.length; i++) {
            List<String> f = lines("sys/devices/system/cpu/cpu" + i + "/cpufreq/cpuinfo_max_freq");
            int mhz = 0;
            try {
                if (!f.isEmpty()) mhz = Integer.parseInt(f.get(0).trim()) / 1000;
            } catch (NumberFormatException ignored) {
            }
            if (part[i] == null && mhz == 0) continue;
            if (mhz > 0) clocks.merge(mhz, 1, Integer::sum);
            if (part[i] != null && small(part[i])) {
                k.little++;
                maxLittle = Math.max(maxLittle, mhz);
            } else {
                k.big++;
                minBig = Math.min(minBig, mhz);
            }
        }
        if (k.big + k.little == 0) k.big = Runtime.getRuntime().availableProcessors();
        k.littleSlowest = k.little > 0 && maxLittle > 0 && maxLittle < minBig
            && clocks.firstEntry().getValue() == k.little; // all of one clock: "every kind but the slowest" leaves out just them
        StringBuilder s = new StringBuilder();
        for (java.util.Map.Entry<Integer, Integer> e : clocks.descendingMap().entrySet())
            s.append(s.length() > 0 ? ", " : "").append(e.getValue()).append(String.format(Locale.US, " × %.2f GHz", e.getKey() / 1000.0));
        k.words = s.toString();
        return known = k;
    }

    /** Arm's small cores: Cortex-A53, A35, A55, A510, A520. */
    private static boolean small(String part) {
        switch (part) {
            case "0xd03":
            case "0xd04":
            case "0xd05":
            case "0xd46":
            case "0xd80": return true;
            default: return false;
        }
    }

    /** Whether the Mac's CPUs can be kept off the small cores with at least two others left. */
    static boolean canLeaveLittle() {
        Cores k = cores();
        return k.littleSlowest && k.big >= 2;
    }

    /**
     * Whether they are unless chosen otherwise: on older chips (all code translated) with four fast cores, where the phone's
     * power management leaves guest CPUs on the small ones and every other CPU waits for them (Snapdragon 870). Newer ones place
     * them well by themselves.
     */
    static boolean littleCoresHurt() {
        return canLeaveLittle() && cores().big >= 4 && !Machines.runsDirectly();
    }

    static void forget() {
        synchronized (DeviceInfo.class) {
            known = null;
        }
    }

    private static List<String> lines(String path) {
        try {
            return Files.readAllLines(new File(root, path).toPath(), StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return java.util.Collections.emptyList();
        }
    }

    static List<String> cpuinfo() {
        return lines("proc/cpuinfo");
    }

    private static long meminfoMb(String what) {
        for (String l : lines("proc/meminfo"))
            if (l.startsWith(what)) {
                try {
                    return Long.parseLong(l.replaceAll("[^0-9]", "")) >> 10;
                } catch (NumberFormatException ignored) {
                }
            }
        return 0;
    }
}
