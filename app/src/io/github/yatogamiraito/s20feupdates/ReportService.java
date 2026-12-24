/*
 * Problem report: one zip with what the phone knows about a problem, for the user to send.
 *
 *   SNAP     the log so far: the phone, its full state now, the whole Android and kernel log, crash/ANR/reboot records
 *   RECORD   the phone, the full state before, everything that happens until it is stopped (Android log, kernel log, a
 *            measurement every 2 s), the full state after, and the same records. The logs start with everything the
 *            phone still remembers from before the recording.
 *   RECOVER  a recording that was cut off (the phone crashed or restarted): packs what had been written, plus the
 *            records of the restart. Run when the app is opened.
 *
 * All reading is done by assets/collect.sh, through su when root is allowed and as this app otherwise. Without root,
 * a ROM that grants READ_LOGS and DUMP gives the Android log (Android asks the user), the end of the kernel log of
 * earlier starts (dropbox) and, at the end, Android's own bug report, which has the kernel log. Every line goes through
 * Cleaner before it is stored.
 *
 * Copyright (C) 2026 YatogamiRaito. GPL-2.0-or-later.
 */
package io.github.yatogamiraito.s20feupdates;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.os.BugreportManager;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

public class ReportService extends Service {
    static final String SNAP = "snap", RECORD = "record", STOP = "stop", RECOVER = "recover";
    static final int IDLE = 0, PREPARING = 1, RECORDING = 2, FINISHING = 3;
    static final int MAX_MINUTES = 60, KEEP = 3;
    static final long NEED_FREE = 600L << 20, STREAM_MAX = 400L << 20;
    /** How collect.sh begins the text it writes in place of a kernel log it may not read. */
    static final String NO_KERNEL_LOG = "No kernel log:";
    static final int NOTE_RUN = 1, NOTE_DONE = 2;

    // what the card shows; written by the worker, read by the activity
    static volatile int phase = IDLE;
    static volatile long startedAt, endsAt;          // SystemClock.elapsedRealtime()
    static volatile boolean recovering;
    static volatile String error;                    // null, "space" or a technical message
    static volatile int finished;                    // grows with every report made: lets the activity notice a new one

    private final Object lock = new Object();
    private boolean stopAsked;
    private final Cleaner cleaner = new Cleaner();
    private boolean root;
    private File script, work;
    private PowerManager.WakeLock wake;

    // ---------------------------------------------------------------- service

    @Override public IBinder onBind(Intent i) { return null; }

    static File workDir(Context c) { return new File(c.getFilesDir(), "report-work"); }

    static boolean unfinished(Context c) { return phase == IDLE && new File(workDir(c), "meta").isFile(); }

    static File lastReport(Context c) {
        File[] f = reports(c);
        return f.length == 0 ? null : f[0];
    }

    /** Newest first. */
    static File[] reports(Context c) {
        File[] f = LogProvider.dir(c).listFiles((d, n) -> n.endsWith(".zip"));
        if (f == null) return new File[0];
        Arrays.sort(f, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        return f;
    }

    static void start(Context c, String action, int minutes) {
        c.startForegroundService(new Intent(c, ReportService.class).setAction(action).putExtra("minutes", minutes));
    }

    static void stop(Context c) { c.startService(new Intent(c, ReportService.class).setAction(STOP)); }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        String a = i == null ? STOP : i.getAction();
        if (STOP.equals(a)) {
            synchronized (lock) { stopAsked = true; lock.notifyAll(); }
            if (phase == IDLE) stopSelf();
            return START_NOT_STICKY;
        }
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("report", getString(R.string.card_report), NotificationManager.IMPORTANCE_LOW));
        nm.createNotificationChannel(new NotificationChannel("report_done", getString(R.string.rp_channel_done), NotificationManager.IMPORTANCE_DEFAULT));
        boolean fresh = phase == IDLE;
        if (fresh) { phase = PREPARING; error = null; recovering = RECOVER.equals(a); }
        startForeground(NOTE_RUN, note(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        if (!fresh) return START_NOT_STICKY;
        nm.cancel(NOTE_DONE);
        final String action = a;
        final int minutes = Math.max(0, Math.min(MAX_MINUTES, i.getIntExtra("minutes", 0)));
        new Thread(() -> {
            try { work(action, minutes); }
            catch (Throwable t) {
                Log.e(MainActivity.TAG, "problem report", t);
                if (error == null) error = String.valueOf(t);
                wipe(workDir(this));      // a report that failed once would fail again at every start
            } finally {
                if (wake != null && wake.isHeld()) wake.release();
                phase = IDLE;
                finished++;
                stopForeground(STOP_FOREGROUND_REMOVE);
                if (error == null) done();
                stopSelf();
            }
        }, "report").start();
        return START_NOT_STICKY;
    }

    private Notification note() {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, "report").setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle(getString(R.string.card_report)).setContentIntent(open).setOngoing(true)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        if (phase == RECORDING) {
            long wall = System.currentTimeMillis() - SystemClock.elapsedRealtime();
            PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, ReportService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
            b.setContentText(getString(R.string.rp_note_recording)).setUsesChronometer(true).setWhen(wall + startedAt)
                    .addAction(new Notification.Action.Builder((Icon) null, getString(R.string.btn_rp_stop), stop).build());
        } else b.setContentText(getString(phase == PREPARING ? R.string.rp_preparing : R.string.rp_finishing));
        return b.build();
    }

    private void phase(int p) {
        phase = p;
        getSystemService(NotificationManager.class).notify(NOTE_RUN, note());
    }

    private void done() {
        PendingIntent send = PendingIntent.getActivity(this, 2, new Intent(this, MainActivity.class).setAction(MainActivity.ACTION_SEND_REPORT)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE);
        getSystemService(NotificationManager.class).notify(NOTE_DONE, new Notification.Builder(this, "report_done")
                .setSmallIcon(android.R.drawable.stat_sys_upload_done).setContentTitle(getString(R.string.rp_note_ready))
                .setContentText(getString(R.string.btn_rp_send)).setContentIntent(send).setAutoCancel(true).build());
    }

    // ---------------------------------------------------------------- the report

    private static String now(String f) { return new SimpleDateFormat(f, Locale.US).format(new Date()); }

    private void work(String action, int minutes) throws Exception {
        work = workDir(this);
        boolean rec = RECORD.equals(action), recover = RECOVER.equals(action);
        if (!recover) wipe(work);
        if (!work.isDirectory() && !work.mkdirs()) throw new IOException("cannot create " + work);
        if (!recover && work.getUsableSpace() < NEED_FREE) { error = "space"; throw new IOException("not enough free space"); }
        // held only while the report is put together: during the recording the phone must be able to sleep as usual
        wake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "raito:report");
        wake.setReferenceCounted(false);
        wake.acquire(15 * 60_000L);

        script = new File(getFilesDir(), "collect.sh");
        try (InputStream in = getAssets().open("collect.sh"); OutputStream out = new FileOutputStream(script)) { in.transferTo(out); }
        root = rootAllowed();
        cleaner.learn(lines("secrets"));

        Map<String, String> meta = new HashMap<>();
        if (recover) {
            for (String l : MainActivity.readFile(new File(work, "meta"), 1 << 16).split("\n")) {
                int e = l.indexOf('=');
                if (e > 0) meta.put(l.substring(0, e), l.substring(e + 1));
            }
            meta.put("cut_off", "yes: the phone restarted or the app was stopped during this recording");
            collect("after", "state", "after");
        } else {
            meta.put("kind", rec ? "recording" : "log so far");
            meta.put("access", root ? "root" : granted("android.permission.READ_LOGS") ? "no root, log permission" : "no root, no log permission");
            meta.put("asked_at", now("yyyy-MM-dd HH:mm:ss Z"));
            save(meta);
            // The logs come first: nothing may be lost while the state is read, and without root Android only asks
            // the user for access while the app is on the screen.
            Stream log = new Stream("2-logs/logcat.txt", rec ? "logcat" : "logcat-now");
            Stream kernel = new Stream("2-logs/kernel.txt", rec ? "kmsg" : "kmsg-now");
            collect("phone", "phone");
            collect("state", "state", rec ? "before" : "now");
            if (rec) {
                Stream samples = new Stream("2-logs/samples.txt", "sample");
                Log.i("RAITO_REPORT", "recording begins");
                meta.put("recording_began", now("yyyy-MM-dd HH:mm:ss Z"));
                meta.put("window_start", now("MM-dd HH:mm:ss"));
                save(meta);
                startedAt = SystemClock.elapsedRealtime();
                endsAt = startedAt + (minutes == 0 ? MAX_MINUTES : minutes) * 60_000L;
                phase(RECORDING);
                wake.release();
                synchronized (lock) {
                    while (!stopAsked && SystemClock.elapsedRealtime() < endsAt) lock.wait(1000);
                }
                wake.acquire(15 * 60_000L);
                Log.i("RAITO_REPORT", "recording ends");
                meta.put("recording_ended", now("yyyy-MM-dd HH:mm:ss Z"));
                meta.put("window_end", now("MM-dd HH:mm:ss"));
                meta.put("recorded_seconds", String.valueOf((SystemClock.elapsedRealtime() - startedAt) / 1000));
                save(meta);
                phase(FINISHING);
                samples.end();
                collect("state", "state", "after");
                log.end();
                kernel.end();
            } else {
                phase(FINISHING);
                log.finish(150);
                kernel.finish(60);
            }
        }
        if (phase != FINISHING) phase(FINISHING);
        collect("history", "history");
        if (!root && granted("android.permission.DUMP")) {
            try { bugreport(); } catch (Throwable t) { Log.i(MainActivity.TAG, "bug report: " + t); meta.put("android_bugreport", String.valueOf(t)); }
        }
        pack(meta);
    }

    private void save(Map<String, String> meta) throws IOException {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, String> e : meta.entrySet()) b.append(e.getKey()).append('=').append(e.getValue()).append('\n');
        try (FileOutputStream o = new FileOutputStream(new File(work, "meta"))) {
            o.write(b.toString().getBytes(StandardCharsets.UTF_8));
            o.getFD().sync();
        }
    }

    private boolean granted(String p) { return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }

    // ---------------------------------------------------------------- running collect.sh

    /** True when su gives this app root (the user allowed it in the root manager). */
    static boolean rootAllowed() {
        try {
            Process p = new ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start();
            p.getOutputStream().close();
            if (!p.waitFor(30, TimeUnit.SECONDS)) { p.destroy(); return false; }
            return new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).contains("uid=0");
        } catch (Throwable t) { return false; }
    }

    private Process collector(String... args) throws IOException {
        String a = String.join(" ", args);
        return (root ? new ProcessBuilder("su", "-c", "sh " + script + " " + a)
                : new ProcessBuilder("/system/bin/sh", "-c", "exec sh " + script + " " + a)).redirectErrorStream(true).start();
    }

    private static BufferedReader reader(InputStream in) { return new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8), 1 << 16); }

    private List<String> lines(String... args) throws IOException {
        List<String> r = new ArrayList<>();
        Process p = collector(args);
        p.getOutputStream().close();
        try (BufferedReader in = reader(p.getInputStream())) { for (String l; (l = in.readLine()) != null; ) r.add(l); }
        return r;
    }

    private Writer open(String name) throws IOException {
        File f = new File(work, name);
        File d = f.getParentFile();
        if (!d.isDirectory() && !d.mkdirs()) throw new IOException("cannot create " + d);
        return new BufferedWriter(new OutputStreamWriter(new FileOutputStream(f), StandardCharsets.UTF_8), 1 << 16);
    }

    /** Where a part of collect.sh's output goes in the zip. */
    static String place(String part) {
        part = part.trim().replaceAll("[^A-Za-z0-9._-]", "_");
        if (part.startsWith("phone")) return "1-phone/" + part;
        if (part.startsWith("before-")) return "3-state-before/" + part.substring(7);
        if (part.startsWith("now-")) return "3-state-now/" + part.substring(4);
        if (part.startsWith("after-")) return "4-state-after/" + part.substring(6);
        if (part.startsWith("history-")) return "5-history/" + part.substring(8);
        return "6-other/" + part;
    }

    /** Runs a part that ends by itself and files its output under the names it announces. */
    private void collect(String what, String... args) throws IOException {
        Process p = collector(args);
        p.getOutputStream().close();
        Writer w = null;
        try (BufferedReader in = reader(p.getInputStream())) {
            for (String l; (l = in.readLine()) != null; ) {
                if (l.startsWith("@@@ ")) { if (w != null) w.close(); w = open(place(l.substring(4))); continue; }
                if (w == null) w = open("6-other/" + what + ".txt");
                w.write(cleaner.clean(l));
                w.write('\n');
            }
        } finally { if (w != null) w.close(); }
    }

    /** One log that is written while it arrives. */
    private final class Stream extends Thread {
        final Process p;
        final File file;
        Stream(String name, String mode) throws IOException {
            super("report-" + mode);
            file = new File(work, name);
            File d = file.getParentFile();
            if (!d.isDirectory() && !d.mkdirs()) throw new IOException("cannot create " + d);
            p = collector(mode);
            if (mode.endsWith("-now")) p.getOutputStream().close();
            start();
        }

        @Override public void run() {
            long n = 0, synced = SystemClock.elapsedRealtime();
            try (FileOutputStream raw = new FileOutputStream(file);
                 Writer w = new BufferedWriter(new OutputStreamWriter(raw, StandardCharsets.UTF_8), 1 << 16);
                 BufferedReader in = reader(p.getInputStream())) {
                for (String l; (l = in.readLine()) != null; ) {
                    l = cleaner.clean(l);
                    w.write(l);
                    w.write('\n');
                    n += l.length() + 1;
                    if (n > STREAM_MAX) { w.write("(cut here: this log reached its size limit)\n"); break; }
                    // a crash of the phone must not take more than the last seconds with it
                    if (SystemClock.elapsedRealtime() - synced > 5000) { w.flush(); raw.getFD().sync(); synced = SystemClock.elapsedRealtime(); }
                }
            } catch (IOException e) { Log.i(MainActivity.TAG, getName() + ": " + e); }
            finally { try { p.getOutputStream().close(); } catch (IOException e) { /* already closed */ } }
        }

        /** Ends a live stream: collect.sh stops its child when its input closes. */
        void end() throws InterruptedException {
            try { p.getOutputStream().close(); } catch (IOException e) { /* already closed */ }
            finish(20);
        }

        void finish(int seconds) throws InterruptedException {
            join(seconds * 1000L);
            if (isAlive()) { p.destroy(); join(2000); }
        }
    }

    // ---------------------------------------------------------------- Android's own bug report (no root)

    private void bugreport() throws Exception {
        File zip = new File(work, "bugreport.zip");
        final CountDownLatch end = new CountDownLatch(1);
        final int[] err = {0};
        ParcelFileDescriptor out = ParcelFileDescriptor.open(zip, ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_TRUNCATE);
        BugreportManager bm = getSystemService(BugreportManager.class);
        // startBugreport and BugreportParams are system API; the ROM's sysconfig allows this app to use both
        Class<?> params = Class.forName("android.os.BugreportParams");
        Object full = params.getConstructor(int.class).newInstance(0);          // BUGREPORT_MODE_FULL
        BugreportManager.BugreportCallback cb = new BugreportManager.BugreportCallback() {
            @Override public void onError(int code) { err[0] = code; end.countDown(); }
            @Override public void onFinished() { end.countDown(); }
        };
        BugreportManager.class.getMethod("startBugreport", ParcelFileDescriptor.class, ParcelFileDescriptor.class, params,
                java.util.concurrent.Executor.class, BugreportManager.BugreportCallback.class)
                .invoke(bm, out, null, full, (java.util.concurrent.Executor) Runnable::run, cb);
        boolean ended = end.await(10, TimeUnit.MINUTES);
        if (!ended || err[0] != 0) { zip.delete(); throw new IOException(ended ? "error " + err[0] : "timed out"); }
        try (ZipInputStream in = new ZipInputStream(new BufferedInputStream(new FileInputStream(zip)))) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                String n = e.getName();
                // only text can be cleaned, so only text goes in
                if (e.isDirectory() || !(n.endsWith(".txt") || n.endsWith(".log") || n.startsWith("FS/data/anr/"))
                        && !n.matches("FS/data/tombstones/tombstone_\\d+")) continue;
                try (Writer w = open("6-android-bugreport/" + n.replaceAll("[^A-Za-z0-9._-]", "_"))) {
                    BufferedReader r = reader(in);
                    for (String l; (l = r.readLine()) != null; ) { w.write(cleaner.clean(l)); w.write('\n'); }
                }
            }
        }
        if (!zip.delete()) Log.i(MainActivity.TAG, "cannot delete the raw bug report");
    }

    // ---------------------------------------------------------------- packing

    private static void top(Writer w, String title, Map<String, int[]> tags, int col) throws IOException {
        List<Map.Entry<String, int[]>> e = new ArrayList<>(tags.entrySet());
        e.removeIf(x -> x.getValue()[col] == 0);
        e.sort((a, b) -> b.getValue()[col] - a.getValue()[col]);
        w.write("\n" + title + "\n");
        for (int i = 0; i < Math.min(40, e.size()); i++) w.write(String.format(Locale.US, "%7d  %s\n", e.get(i).getValue()[col], e.get(i).getKey()));
        if (e.isEmpty()) w.write("  none\n");
    }

    private void pack(Map<String, String> meta) throws IOException {
        String from = meta.get("window_start"), to = meta.getOrDefault("window_end", "99");
        Map<String, int[]> tags = new HashMap<>();        // tag -> {all, inside the recording}
        int[] n = new int[4];
        boolean noKernel = false;
        File log = new File(work, "2-logs/logcat.txt"), kernel = new File(work, "2-logs/kernel.txt");
        if (log.isFile()) try (BufferedReader in = reader(new FileInputStream(log)); Writer w = open("2-logs/logcat-warnings.txt")) {
            for (String l; (l = in.readLine()) != null; ) {
                n[0]++;
                if (!Cleaner.logWarning(l)) continue;
                n[1]++;
                w.write(l);
                w.write('\n');
                int[] c = tags.computeIfAbsent(Cleaner.level(l) + " " + Cleaner.tag(l), k -> new int[2]);
                c[0]++;
                String at = l.length() > 14 ? l.substring(0, 14) : l;
                if (from != null && at.compareTo(from) >= 0 && at.compareTo(to) <= 0) c[1]++;
            }
        }
        if (kernel.isFile()) try (BufferedReader in = reader(new FileInputStream(kernel)); Writer w = open("2-logs/kernel-warnings.txt")) {
            for (String l; (l = in.readLine()) != null; ) {
                if (l.startsWith(NO_KERNEL_LOG)) noKernel = true;
                if (noKernel) { w.write(l); w.write('\n'); continue; }       // the reason, in both files
                n[2]++;
                if (!Cleaner.kernelWarning(l)) continue;
                n[3]++;
                w.write(l);
                w.write('\n');
            }
        }
        String kernelLog = n[2] + " lines, " + n[3] + " warnings and errors";
        if (noKernel) {
            int old = 0;
            File box = new File(work, "5-history/dropbox.txt");
            if (box.isFile()) try (BufferedReader in = reader(new FileInputStream(box))) {
                for (String l; (l = in.readLine()) != null; ) if (Cleaner.lastKernelLog(l)) old++;
            }
            kernelLog = "not available without root" + (old == 0 ? "" : "; " + old + " records from earlier starts in 5-history/dropbox.txt");
        }
        String model = MainActivity.model();
        try (Writer w = open("0-summary.txt")) {
            w.write("Raito problem report, format 1\n\n");
            String[][] head = {
                {"kind", meta.get("kind")}, {"access", meta.get("access")}, {"asked at", meta.get("asked_at")},
                {"recording began", meta.get("recording_began")}, {"recording ended", meta.get("recording_ended")},
                {"recorded seconds", meta.get("recorded_seconds")}, {"cut off", meta.get("cut_off")},
                {"Android bug report", meta.get("android_bugreport")}, {"packed at", now("yyyy-MM-dd HH:mm:ss Z")},
                {"model", model}, {"firmware", MainActivity.prop("ro.boot.bootloader", "?")},
                {"ROM", MainActivity.prop("ro.unica.version", "?")}, {"kernel", MainActivity.kernelRelease()},
                {"memory", memTotal()}, {"app", appVersion()},
                {"Android log", n[0] + " lines, " + n[1] + " warnings and errors"},
                {"kernel log", kernelLog}};
            for (String[] h : head) if (h[1] != null) w.write(String.format(Locale.US, "%-20s %s\n", h[0] + ":", h[1]));
            w.write("\nThe logs also hold what the phone remembered from before this report was asked for.\n"
                    + "\"Permission denied\" in a part means it needs root; it does not mean there was nothing.\n");
            if (from != null) top(w, "Most frequent warnings and errors DURING the recording (count, level, tag):", tags, 1);
            top(w, "Most frequent warnings and errors in the whole log (count, level, tag):", tags, 0);
        }

        File dir = LogProvider.dir(this);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
        String kind = meta.containsKey("cut_off") ? "cutoff" : "recording".equals(meta.get("kind")) ? "record" : "log";
        File part = new File(dir, "report.part");
        File out = new File(dir, "raito-" + kind + "-" + model.replaceAll("[^A-Za-z0-9-]", "_") + "-" + now("yyyyMMdd-HHmmss") + ".zip");
        try (ZipOutputStream z = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(part), 1 << 16))) { zip(z, work, ""); }
        if (!part.renameTo(out)) throw new IOException("cannot rename the report");
        wipe(work);
        File[] all = reports(this);
        for (int i = KEEP; i < all.length; i++) if (!all[i].delete()) Log.i(MainActivity.TAG, "cannot delete " + all[i]);
    }

    private static void zip(ZipOutputStream z, File d, String prefix) throws IOException {
        File[] fs = d.listFiles();
        if (fs == null) return;
        Arrays.sort(fs);
        for (File f : fs) {
            if (f.isDirectory()) { zip(z, f, prefix + f.getName() + "/"); continue; }
            if (prefix.isEmpty() && !f.getName().equals("0-summary.txt")) continue;     // meta
            z.putNextEntry(new ZipEntry(prefix + f.getName()));
            try (InputStream in = new FileInputStream(f)) { in.transferTo(z); }
            z.closeEntry();
        }
    }

    static String memTotal() {
        String m = MainActivity.readSmall(new File("/proc/meminfo"));
        return m == null ? "?" : m.split("\n")[0].replaceAll("\\s+", " ");
    }

    private String appVersion() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Throwable t) { return "?"; }
    }

    static void wipe(File d) {
        File[] fs = d.listFiles();
        if (fs != null) for (File f : fs) { if (f.isDirectory()) wipe(f); else if (!f.delete()) Log.i(MainActivity.TAG, "cannot delete " + f); }
        if (d.exists() && !d.delete()) Log.i(MainActivity.TAG, "cannot delete " + d);
    }
}
