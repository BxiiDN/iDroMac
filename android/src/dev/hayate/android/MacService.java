package dev.hayate.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * Keeps a running Mac's process (":vm") in the foreground while its window is not: without it,
 * Android counts the process as cached once another app is in front and its low-memory killer ends
 * it first (the guest's RAM makes it the largest), so the Mac dies mid-session. The same for an install, which Android
 * also starts again after it had to end the process.
 */
public final class MacService extends Service {
    private static final String CHANNEL = "mac";

    /** Starts the service for the Mac named {@code name} (from the Mac's activity, in the foreground). */
    static void start(android.content.Context c, String name) {
        try {
            c.startForegroundService(new Intent(c, MacService.class).putExtra("name", name));
        } catch (RuntimeException e) {
            android.util.Log.w("hayate", "foreground service not started: " + e);
        }
    }

    /** Starts the service while {@link Installer} installs macOS on the Mac named {@code name}; false: Android does not allow it now. */
    static boolean startInstall(android.content.Context c, String name) {
        try {
            c.startForegroundService(new Intent(c, MacService.class).putExtra("name", name).putExtra("install", true));
            return true;
        } catch (RuntimeException e) {
            android.util.Log.w("hayate", "foreground service not started: " + e);
            return false;
        }
    }

    private static final String RESULTS = "install";
    private static final int RUNS = 1, RESULT = 2;
    /** Whether it is in front for an install. */
    static volatile boolean installs;

    /** The notification while {@code name} runs, or is installed ({@code j}: how far that is, or null). */
    private static Notification running(android.content.Context c, String name, boolean install, Installer.Job j) {
        PendingIntent open = PendingIntent.getActivity(c, 0,
            new Intent(c, install ? NewMacActivity.class : MainActivity.class).addFlags(install ? Intent.FLAG_ACTIVITY_NEW_TASK : Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = new Notification.Builder(c, CHANNEL)
            .setSmallIcon(install ? R.drawable.ic_download : R.drawable.ic_notif_mac)
            .setContentTitle(c.getString(install ? R.string.service_installing_title : R.string.service_running_title, name != null ? name : "Mac"))
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true);
        if (install) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        if (j != null) {
            if (!j.detail.isEmpty()) b.setContentText(j.detail).setStyle(new Notification.BigTextStyle().bigText(j.detail));
            if (j.minutesLeft >= 0) b.setSubText(c.getString(R.string.stage_left, j.minutesLeft));
            if (j.waiting == Installer.WAIT_NONE) b.setProgress(1000, (int) (Math.max(0, j.fraction) * 1000), j.fraction < 0);
        }
        return b.build();
    }

    /** How far the install is. */
    static void progress(android.content.Context c, Installer.Job j) {
        if (installs) c.getSystemService(NotificationManager.class).notify(RUNS, running(c, j.name, true, j));
    }

    private static void tell(android.content.Context c, String title, String words) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(RESULTS, c.getString(R.string.service_channel_install), NotificationManager.IMPORTANCE_DEFAULT));
        nm.notify(RESULT, new Notification.Builder(c, RESULTS)
            .setSmallIcon(R.drawable.ic_notif_mac)
            .setContentTitle(title)
            .setContentText(words)
            .setStyle(new Notification.BigTextStyle().bigText(words))
            .setContentIntent(PendingIntent.getActivity(c, 1, new Intent(c, HomeActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .build());
    }

    /** The download is whole (or the restore was cut short), but Android lets the rest start only from a screen of the app. */
    static void readyToGoOn(android.content.Context c, Installer.Job j) {
        String name = j != null ? j.name : Installer.name(c);
        tell(c, c.getString(R.string.service_go_on_title, name != null ? name : "Mac"), c.getString(R.string.service_go_on));
    }

    /** An install ended: said where nobody looks, and its process, which can run no other machine, goes if no screen needs it. */
    static void ended(android.content.Context c, Installer.Job j) {
        installs = false;
        c.stopService(new Intent(c, MacService.class));
        if (!NewMacActivity.visible && !j.cancelled) tell(c, c.getString(j.ok ? R.string.inst_done : R.string.home_install_stopped), j.message);
        if (NewMacActivity.open > 0) return;
        ExitInfo.mark(c, "an install ended in the background");
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, getString(R.string.service_channel_name), NotificationManager.IMPORTANCE_LOW));
        // Without an intent Android started it again, after it ended the process: only an install goes on then.
        boolean install = intent == null || intent.getBooleanExtra("install", false);
        String name = intent != null ? intent.getStringExtra("name") : Installer.name(this);
        Installer.Job j = install ? Installer.job : null;
        Notification n = running(this, name, install, j != null && !j.finished ? j : null);
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(RUNS, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(RUNS, n);
            }
        } catch (RuntimeException e) {
            android.util.Log.w("hayate", "startForeground: " + e);
            if (install && Installer.pending(this)) InstallJob.soon(this);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!install) return START_NOT_STICKY;
        installs = true;
        if (Installer.resume(this, false) == null) {
            installs = false;
            stopSelf();
            return START_NOT_STICKY;
        }
        nm.cancel(RESULT); // "tap to go on" is answered
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        installs = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
