package dev.hayate.android;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;

/**
 * Tries one GPU driver in a process of its own (":gputest"): a driver loads once per process, and a bad one may end it or never
 * answer. What it finds goes line by line to the file GpuTest reads; the process ends with the test.
 */
public final class GpuTestService extends Service {
    private boolean started;

    @Override
    public IBinder onBind(Intent in) {
        if (!started) {
            started = true;
            Thread t = new Thread(null, () -> test(in), "gpu-test", 8 << 20);
            t.setDaemon(true);
            t.start();
        }
        return new Binder(); // its end is the end of this process
    }

    private void test(Intent in) {
        try {
            Native.setEnv("HV_PVG_VK_CACHE=" + in.getStringExtra("cache"));
            String driver = in.getStringExtra("driver");
            if (driver != null) Native.setEnv(driver);
            Native.driverTest(in.getIntExtra("width", 1280), in.getIntExtra("height", 800), in.getIntExtra("ms", 3000), in.getStringExtra("out"));
        } catch (Throwable e) {
            android.util.Log.e("gpu-test", "test", e); // no "done": it failed
        }
        // At once: a driver may crash as it is taken down, which no Mac does either (its process is ended the same way).
        android.os.Process.killProcess(android.os.Process.myPid());
    }
}
