package dev.hayate.android;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;

/**
 * Looks every quarter of an hour whether an install that is under way still runs, also after the device restarted: Android,
 * or a maker's own battery saver, may have ended its process. It starts the service again; where Android does not allow
 * that from the background, the download goes on in here, as long as the job may run, and the next one takes over.
 */
public final class InstallJob extends JobService {
    private static final int REGULAR = 71, SOON = 72;
    private static InstallJob holding;
    private JobParameters params;

    private static JobInfo.Builder info(Context c, int id) {
        return new JobInfo.Builder(id, new ComponentName(c, InstallJob.class)).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY);
    }

    private static void schedule(Context c, JobInfo i) {
        try {
            c.getSystemService(JobScheduler.class).schedule(i);
        } catch (RuntimeException e) {
            android.util.Log.w("hayate", "install job: " + e);
        }
    }

    /** While an install is under way. */
    static void keep(Context c) {
        schedule(c, info(c, REGULAR).setPeriodic(15 * 60_000L).setPersisted(true).build());
    }

    /** As soon as Android lets it. */
    static void soon(Context c) {
        schedule(c, info(c, SOON).setMinimumLatency(1000).build());
    }

    static void cancel(Context c) {
        JobScheduler s = c.getSystemService(JobScheduler.class);
        s.cancel(REGULAR);
        s.cancel(SOON);
    }

    /** The install's thread ended. */
    static synchronized void done() {
        if (holding == null) return;
        holding.jobFinished(holding.params, false);
        holding = null;
    }

    @Override
    public boolean onStartJob(JobParameters p) {
        if (!Installer.pending(this)) {
            if (Installer.job == null) cancel(this);
            return false;
        }
        Installer.Job j = Installer.job;
        if (j != null) { // it runs; perhaps it waits for the connection there is now
            j.wake();
            return false;
        }
        if (MacService.startInstall(this, Installer.name(this))) return false;
        synchronized (InstallJob.class) {
            if (Installer.resume(this, true) == null) {
                if (Installer.RESTORING.equals(Installer.stage(this))) MacService.readyToGoOn(this, null);
                return false;
            }
            params = p;
            holding = this;
        }
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters p) {
        synchronized (InstallJob.class) {
            if (holding != this) return false;
            holding = null;
        }
        Installer.Job j = Installer.job;
        if (j == null || !j.limited) return false; // the service has it now
        j.paused = true;
        j.wake();
        return true;
    }
}
