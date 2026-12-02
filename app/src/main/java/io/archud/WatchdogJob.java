package io.archud;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;

/**
 * Watchdog for ARC LINK: every 15 minutes Android runs this, even after a reboot, and if the ARC LINK switch is on it
 * makes sure the link service, its locks and the announcements are running. It covers a process that Android killed
 * and did not restart. It cannot revive an app that was force-stopped by hand: Android allows nothing to run for such
 * an app until someone opens it.
 */
public class WatchdogJob extends JobService {
    private static final int JOB_ID = 7301;
    private static final long EVERY_MS = 15 * 60 * 1000L;

    /** Makes sure the periodic check is scheduled (once; a pending job is left alone). */
    static void schedule(Context c) {
        try {
            JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null || js.getPendingJob(JOB_ID) != null) {
                return;
            }
            js.schedule(new JobInfo.Builder(JOB_ID, new ComponentName(c, WatchdogJob.class))
                    .setPeriodic(EVERY_MS)
                    .setPersisted(true)
                    .build());
        } catch (RuntimeException ignored) {
            // scheduling refused; the boot receiver and the next app start still bring ARC LINK up
        }
    }

    static void cancel(Context c) {
        try {
            JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js != null) {
                js.cancel(JOB_ID);
            }
        } catch (RuntimeException ignored) {
            // nothing to cancel
        }
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        if (Prefs.get(this).getBoolean(Prefs.LINK_ON, false)) {
            LinkServer.sync(this);
        }
        return false;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return false;
    }
}
