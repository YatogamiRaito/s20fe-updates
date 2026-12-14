/*
 * Health check: looks for known problems on this phone and, where the ROM allows it, asks for a repair.
 *
 * Apps cannot read the protected state (Qualcomm's saved audio calibration changes, boot reasons), so the ROM's
 * boot-time script (vendor/bin/init.raito.repair.sh, ROMs from 2026.12.15 on) writes a report to
 * /cache/recovery/last_raito-repair.txt every boot. The repair itself also runs there, before the audio service
 * starts: the app only leaves /cache/recovery/raito-repair.req and restarts the phone. The repair button is shown
 * only when the report says the ROM's reset is switched on.
 *
 * Copyright (C) 2026 YatogamiRaito. GPL-2.0-or-later.
 */
package io.github.yatogamiraito.s20feupdates;

import android.os.Environment;
import android.os.PowerManager;
import android.os.StatFs;
import android.os.SystemClock;
import android.text.format.Formatter;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

final class Health {
    static final File REPORT = new File("/cache/recovery/last_raito-repair.txt");
    static final File REQUEST = new File("/cache/recovery/raito-repair.req");
    /** The SM-G781B files init.r8q.variant.rc bind-mounts over the SM-G780G ones: 8 audio, 10 camera, 12 IPA. */
    static final String AUDIO_DIR = "/vendor/etc/audconf/OPEN/";
    static final int AUDIO_FILES = 8;
    /** Samsung reset reasons (/proc/reset_reason) that mean the phone did not restart on purpose: kernel panic,
     *  watchdog, sudden power loss, warm reset, heat. */
    static final Pattern UNEXPECTED = Pattern.compile("^(KP|DP|SP|WP|TP)ON$");
    static final Pattern OUR_KERNEL = Pattern.compile("^4\\.19\\.\\d+-cip\\d+-.*-g[0-9a-f]{12}.*");

    final MainActivity a;
    LinearLayout card, results;
    Button scanBtn, reportBtn, repairBtn;
    TextView reportText;
    boolean repairArmed;
    int problems, notes;

    Health(MainActivity a) { this.a = a; }

    LinearLayout build() {
        card = a.card();
        a.addTitle(card, R.string.card_health);
        card.addView(a.text(a.getString(R.string.health_intro), 13f, R.color.text_secondary, false));
        results = new LinearLayout(a);
        results.setOrientation(LinearLayout.VERTICAL);
        card.addView(results);
        scanBtn = a.button(R.string.btn_health_scan, new View.OnClickListener() { public void onClick(View v) { scan(); } });
        a.addButton(card, scanBtn);
        repairBtn = a.button(R.string.btn_health_repair, new View.OnClickListener() {
            public void onClick(View v) {
                if (!repairArmed) { repairArmed = true; repairBtn.setText(R.string.btn_health_repair_confirm); return; }
                repair();
            }
        });
        repairBtn.setVisibility(View.GONE);
        a.addButton(card, repairBtn);
        reportBtn = a.button(R.string.btn_health_report_show, new View.OnClickListener() {
            public void onClick(View v) {
                boolean show = !reportText.isShown();
                reportText.setVisibility(show ? View.VISIBLE : View.GONE);
                reportBtn.setText(show ? R.string.btn_health_report_hide : R.string.btn_health_report_show);
            }
        });
        reportBtn.setVisibility(View.GONE);
        a.addButton(card, reportBtn);
        reportText = a.text("", 12f, R.color.text_secondary, false);
        reportText.setTextIsSelectable(true);
        reportText.setVisibility(View.GONE);
        card.addView(reportText);
        return card;
    }

    void scan() {
        results.removeAllViews();
        problems = 0;
        notes = 0;
        String model = MainActivity.prop("ro.boot.em.model", MainActivity.prop("ro.product.vendor.model", "?"));
        String report = null;
        try { if (REPORT.isFile()) report = MainActivity.readFile(REPORT, 64 << 10); }
        catch (Throwable t) { Log.i(MainActivity.TAG, "repair report: " + t); }
        // The report names the boot it was written in (kernel boot_id). Its date cannot be used: the ROM writes the
        // first report before the clock is set. Without a readable boot_id, fall back to the late report's mtime.
        String myBoot = MainActivity.readSmall(new File("/proc/sys/kernel/random/boot_id"));
        myBoot = myBoot == null ? "" : myBoot.trim();
        String repBoot = report == null ? "" : MainActivity.lineValue(report.replace(": ", "="), "boot_id");
        boolean fresh;
        if (!myBoot.isEmpty() && !repBoot.isEmpty()) fresh = myBoot.equals(repBoot);
        else fresh = report != null && report.contains("phase: late")
                && REPORT.lastModified() >= System.currentTimeMillis() - SystemClock.elapsedRealtime() - 60_000L;

        // 1. model files
        int bound = countAudioBinds();
        if (bound < 0) row(3, a.getString(R.string.hc_layer_unread));
        else if ("SM-G781B".equals(model)) {
            if (bound >= AUDIO_FILES) row(0, a.getString(R.string.hc_layer_ok, bound));
            else row(2, a.getString(R.string.hc_layer_bad, bound, AUDIO_FILES));
        } else if ("SM-G780G".equals(model)) {
            if (bound == 0) row(0, a.getString(R.string.hc_layer_g780g));
            else row(2, a.getString(R.string.hc_layer_g780g_bound, bound));
        } else row(2, a.getString(R.string.hc_layer_unknown, model));

        // 2. kernel
        String k = MainActivity.kernelRelease();
        if (OUR_KERNEL.matcher(k).matches()) row(0, a.getString(R.string.hc_kernel_ok));
        else row(2, a.getString(R.string.hc_kernel_other, k));

        // 3. the ROM's boot-time report
        if (report == null) row(1, a.getString(R.string.hc_service_none));
        else if (!fresh) row(1, a.getString(R.string.hc_service_stale));
        else row(0, a.getString(R.string.hc_service_ok));

        if (report != null) {
            // 4. saved audio calibration changes (Qualcomm ACDB delta files)
            int deltas = 0;
            boolean inDelta = false;
            for (String l : report.split("\n")) {
                if (l.startsWith("acdb_delta:")) { inDelta = true; continue; }
                if (inDelta && !l.startsWith("  ")) inDelta = false;
                if (inDelta && l.trim().endsWith("delta")) deltas++;
            }
            boolean suspect = fresh && report.contains("would delete:");
            if (report.contains("acdb_delta_dir: unreadable")) row(1, a.getString(R.string.hc_deltas_unreadable));
            else if (suspect) row(1, a.getString(R.string.hc_deltas_suspect, deltas));
            else if (deltas == 0) row(0, a.getString(R.string.hc_deltas_none));
            else row(3, a.getString(R.string.hc_deltas_some, deltas));

            // 5. starts: "<boot id> <bootloader reason> <date>", or "-" for a start that never finished
            List<String> reasons = new ArrayList<>();
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
            long weekAgo = System.currentTimeMillis() - 7L * 24 * 3600 * 1000;
            String myId = myBoot.contains("-") ? myBoot.substring(0, myBoot.indexOf('-')) : myBoot;
            int unfinished = 0;
            boolean inBoots = false;
            for (String l : report.split("\n")) {
                if (l.startsWith("boots")) { inBoots = true; continue; }
                if (inBoots && !l.startsWith("  ")) inBoots = false;
                if (!inBoots) continue;
                String[] p = l.trim().split(" ", 3);
                if (p.length < 3) continue;
                if (p[2].equals("-")) { if (!p[0].equals(myId)) unfinished++; continue; }
                try {
                    Date d = f.parse(p[2]);
                    if (d != null && d.getTime() >= weekAgo) reasons.add(p[1]);
                } catch (Throwable e) { Log.i(MainActivity.TAG, "boot line: " + l); }
            }
            if (!reasons.isEmpty()) row(3, a.getString(R.string.hc_boots, reasons.size(), summarize(reasons)));
            List<String> bad = new ArrayList<>();
            for (String x : reasons) if (UNEXPECTED.matcher(x).matches()) bad.add(x);
            if (!bad.isEmpty()) row(1, a.getString(R.string.hc_boots_bad, bad.size(), summarize(bad)));
            if (unfinished > 0) row(1, a.getString(R.string.hc_boots_unfinished, unfinished));

            boolean resetOn = report.contains("acdb_reset_enabled: 1");
            repairBtn.setVisibility(resetOn && REQUEST.getParentFile() != null && REQUEST.getParentFile().canWrite() ? View.VISIBLE : View.GONE);
            reportText.setText(report.trim());
            reportBtn.setVisibility(View.VISIBLE);
        }

        // 6. blur
        if ("true".equals(MainActivity.prop("persist.sys.unica.nativeblur", ""))) row(1, a.getString(R.string.hc_blur_on));
        else row(0, a.getString(R.string.hc_blur_off));

        // 7. free storage
        try {
            StatFs s = new StatFs(Environment.getDataDirectory().getPath());
            long free = s.getAvailableBytes(), total = s.getTotalBytes();
            String freeText = Formatter.formatShortFileSize(a, free);
            if (free < 5L * 1024 * 1024 * 1024 || free * 10 < total) row(1, a.getString(R.string.hc_storage_low, freeText));
            else row(0, a.getString(R.string.hc_storage_ok, freeText));
        } catch (Throwable t) { Log.i(MainActivity.TAG, "statfs: " + t); }

        // 8. heat
        try {
            int st = a.getSystemService(PowerManager.class).getCurrentThermalStatus();
            if (st >= PowerManager.THERMAL_STATUS_MODERATE) row(1, a.getString(R.string.hc_hot));
        } catch (Throwable t) { Log.i(MainActivity.TAG, "thermal: " + t); }

        TextView sum = a.text(a.getString(R.string.hc_summary, problems, notes), 13f,
                problems > 0 ? R.color.err : notes > 0 ? R.color.warn : R.color.ok, true);
        sum.setPadding(0, a.dp(6), 0, 0);
        results.addView(sum);
        a.say("Health check: " + problems + " problems, " + notes + " notes");
    }

    /** level: 0 ok, 1 note, 2 problem, 3 information */
    void row(int level, String msg) {
        String mark = level == 0 ? "✓ " : level == 2 ? "✗ " : level == 1 ? "! " : "• ";
        int color = level == 0 ? R.color.ok : level == 2 ? R.color.err : level == 1 ? R.color.warn : R.color.text_secondary;
        if (level == 1) notes++;
        if (level == 2) problems++;
        TextView t = a.text(mark + msg, 13f, color, false);
        t.setTextIsSelectable(true);
        t.setPadding(0, a.dp(3), 0, a.dp(3));
        results.addView(t);
    }

    static int countAudioBinds() {
        String m = readMounts();
        int n = 0;
        if (m == null) return -1;
        for (String l : m.split("\n")) {
            String[] p = l.split(" ");
            if (p.length > 1 && p[1].startsWith(AUDIO_DIR)) n++;
        }
        return n;
    }

    static String readMounts() {
        try { return MainActivity.readFile(new File("/proc/self/mounts"), 4 << 20); }
        catch (Throwable t) { return null; }
    }

    /** "reason x3, other" for the distinct reasons, most frequent first. */
    static String summarize(List<String> reasons) {
        java.util.LinkedHashMap<String, Integer> c = new java.util.LinkedHashMap<>();
        for (String r : reasons) c.merge(r.isEmpty() ? "?" : r, 1, Integer::sum);
        List<java.util.Map.Entry<String, Integer>> e = new ArrayList<>(c.entrySet());
        e.sort((x, y) -> y.getValue() - x.getValue());
        StringBuilder b = new StringBuilder();
        for (java.util.Map.Entry<String, Integer> x : e) {
            if (b.length() > 0) b.append(", ");
            b.append(x.getKey());
            if (x.getValue() > 1) b.append(" ×").append(x.getValue());
        }
        return b.toString();
    }

    void repair() {
        repairArmed = false;
        repairBtn.setText(R.string.btn_health_repair);
        try (FileOutputStream o = new FileOutputStream(REQUEST)) {
            o.write("acdb\n".getBytes(StandardCharsets.UTF_8));
            o.getFD().sync();
        } catch (Throwable t) {
            a.say("ERROR: cannot leave the repair request in /cache/recovery: " + t);
            return;
        }
        a.say("Repair requested; restarting.");
        a.setStatus(a.getString(R.string.status_repair_restart), R.color.warn);
        try { a.getSystemService(PowerManager.class).reboot(null); }
        catch (Throwable t) { Log.i(MainActivity.TAG, "reboot failed: " + t); }
    }
}
