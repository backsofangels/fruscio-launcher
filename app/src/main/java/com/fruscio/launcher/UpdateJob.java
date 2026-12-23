package com.fruscio.launcher;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/**
 * Looks for updates while the user is reading, and calls for attention with a notification: the
 * launcher never takes the screen by itself.
 */
public class UpdateJob extends JobService {
    private static final String TAG = "FruscioLauncher";
    private static final int JOB = 1;
    private static final int NOTICE = 1;
    private static final String CHANNEL = "updates";
    private static final long EVERY_MS = 6 * 60 * 60 * 1000L;

    /**
     * Runs once per period, and only with a network: started offline, it runs when the network comes
     * back. Scheduled once, because scheduling again restarts the period.
     */
    static void schedule(Context context) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler.getPendingJob(JOB) != null) return;
        scheduler.schedule(new JobInfo.Builder(JOB, new ComponentName(context, UpdateJob.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(EVERY_MS)
                .build());
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        new Thread(() -> {
            boolean failed = false;
            for (Updater updater : new Updater[] {Updater.fruscio(this), Updater.self(this)}) {
                try {
                    updater.download((version, percent) -> { });
                } catch (Exception e) {
                    Log.w(TAG, "Background update check failed", e);
                    failed = true;
                }
            }
            notifyReady(this);
            jobFinished(params, failed); // failed: again soon, with backoff
        }).start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }

    /** Announces the download HOME would offer first, unless the launcher is already on screen. */
    static void notifyReady(Context context) {
        if (MainActivity.resumed) return;
        Updater self = Updater.self(context);
        Updater fruscio = Updater.fruscio(context);
        Updater updater = self.readySession() != -1 && !self.snoozed() ? self
                : fruscio.readySession() != -1 && !fruscio.snoozed() ? fruscio : null;
        if (updater == null) return;

        NotificationManager manager = context.getSystemService(NotificationManager.class);
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(new NotificationChannel(
                    CHANNEL, "Fruscio Launcher", NotificationManager.IMPORTANCE_HIGH));
            builder = new Notification.Builder(context, CHANNEL);
        } else {
            // High priority and a (silent) vibration pattern make it pop up over the reader.
            builder = new Notification.Builder(context)
                    .setPriority(Notification.PRIORITY_HIGH)
                    .setVibrate(new long[0]);
        }
        int heading = updater == self ? R.string.ready_self_title
                : updater.installedVersion() != null ? R.string.ready_update_title
                : R.string.ready_install_title;
        String version = updater.readyTag().replaceFirst("^v", "");
        // shortcut: POST_NOTIFICATIONS is never asked for, ask it if a tablet runs Android 13+.
        manager.notify(NOTICE, builder
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(context.getString(heading))
                .setContentText(context.getString(R.string.notice, version))
                .setContentIntent(PendingIntent.getActivity(context, 0,
                        new Intent(context, MainActivity.class), PendingIntent.FLAG_IMMUTABLE))
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .build());
    }

    static void cancelNotice(Context context) {
        context.getSystemService(NotificationManager.class).cancel(NOTICE);
    }
}
