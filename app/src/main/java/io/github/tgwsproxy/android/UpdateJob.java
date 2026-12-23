package io.github.tgwsproxy.android;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;

/** Downloads new core releases even while the proxy is switched off. */
public class UpdateJob extends JobService {
    private static final int ID = 7;

    static void schedule(Context c) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js.getPendingJob(ID) != null) return;
        js.schedule(new JobInfo.Builder(ID, new ComponentName(c, UpdateJob.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(12 * 60 * 60 * 1000L)
                .build());
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        if (!Prefs.settings(this).optBoolean("auto_update")) return false;
        new Thread(() -> {
            try {
                App.core().callAttr("check_update", true);
                Zapret.update(getApplicationContext());
            } finally {
                jobFinished(params, false);
            }
        }).start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return false;
    }
}
