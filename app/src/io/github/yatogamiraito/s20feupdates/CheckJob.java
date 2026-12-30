/*
 * Looks at the signed lists once a day and tells the user about something new: a kernel, a version of this app or a ROM
 * release. It downloads nothing but the lists and installs nothing. Each new thing is announced once. The user can turn it
 * off on the Updates page.
 *
 * Copyright (C) 2026 YatogamiRaito. GPL-2.0-or-later.
 */
package io.github.yatogamiraito.s20feupdates;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.IOException;

public class CheckJob extends JobService {
    static final int JOB = 1, SOON = 2, NOTE = 10;
    static final long DAY = 24L * 60 * 60 * 1000;

    static boolean wanted(Context c) { return c.getSharedPreferences("s20fe", 0).getBoolean("daily", true); }

    /** Schedules or cancels the daily check, as the user chose; the job already planned is left alone. */
    static void plan(Context c) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (!wanted(c)) { js.cancel(JOB); return; }
        if (js.getPendingJob(JOB) != null) return;
        js.schedule(new JobInfo.Builder(JOB, new ComponentName(c, CheckJob.class)).setPeriodic(DAY)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setRequiresBatteryNotLow(true).setPersisted(true).build());
    }

    /**
     * The phone started. Where an install had more to do than it did, look once more and tell of the rest. (A job made
     * before the restart would not be there: Android writes jobs down some seconds later, and the phone is off by then.)
     */
    public static final class Started extends BroadcastReceiver {
        @Override public void onReceive(Context c, Intent i) {
            SharedPreferences prefs = c.getSharedPreferences("s20fe", 0);
            if (!Intent.ACTION_BOOT_COMPLETED.equals(i.getAction()) || !prefs.getBoolean("go_on", false)) return;
            prefs.edit().remove("go_on").remove("announced_rom").remove("announced_kernel").apply();
            c.getSystemService(JobScheduler.class).schedule(new JobInfo.Builder(SOON, new ComponentName(c, CheckJob.class))
                    .setMinimumLatency(60 * 1000).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true).build());
        }
    }

    @Override public boolean onStartJob(JobParameters p) {
        new Thread(() -> {
            boolean again = false;
            try { check(); }
            catch (IOException e) { Log.i(MainActivity.TAG, "daily check: " + e); again = true; }
            catch (Throwable t) { Log.e(MainActivity.TAG, "daily check", t); }
            jobFinished(p, again);
        }, "daily check").start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters p) { return true; }

    private void check() throws Exception {
        SharedPreferences prefs = getSharedPreferences("s20fe", 0);
        Check k = Check.run(this, prefs, false, s -> Log.i(MainActivity.TAG, s));
        if (k == null) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (!nm.areNotificationsEnabled()) return;
        nm.createNotificationChannel(new NotificationChannel("updates", getString(R.string.card_updates), NotificationManager.IMPORTANCE_DEFAULT));
        String rom = MainActivity.isRom(k) ? k.way.through.get(k.way.through.size() - 1) : k.wholeRom;
        if (rom != null) tell(nm, prefs, "rom", rom, R.string.status_rom_available, rom);
        if (!MainActivity.isRom(k) && !k.restarts.isEmpty()) tell(nm, prefs, "kernel", k.restarts.get(0).release, R.string.status_kernel_available, k.restarts.get(0).name);
        if (k.app != null) tell(nm, prefs, "app", k.app.release, R.string.status_app_available, k.app.name);
    }

    /** One notification per kind, and only once for each new thing. */
    private void tell(NotificationManager nm, SharedPreferences prefs, String kind, String id, int what, String version) {
        if (id.equals(prefs.getString("announced_" + kind, ""))) return;
        PendingIntent open = PendingIntent.getActivity(this, 3, new Intent(this, MainActivity.class).setAction(MainActivity.ACTION_CHECK)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE);
        nm.notify(kind, NOTE, new Notification.Builder(this, "updates").setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(getString(what)).setContentText(getString(R.string.info_available, version)).setContentIntent(open).setAutoCancel(true).build());
        prefs.edit().putString("announced_" + kind, id).apply();
    }
}
