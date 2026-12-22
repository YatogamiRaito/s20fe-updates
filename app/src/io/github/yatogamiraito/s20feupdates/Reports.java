/*
 * The "Problem report" card: save the log so far, or record while the problem happens, then send the zip through
 * Android's share sheet (Telegram, mail, ...). The work is done by ReportService; this only shows it.
 *
 * Copyright (C) 2026 YatogamiRaito. GPL-2.0-or-later.
 */
package io.github.yatogamiraito.s20feupdates;

import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.format.Formatter;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.util.Locale;

final class Reports {
    final MainActivity a;
    TextView access, status;
    Button snapBtn, rec5Btn, recBtn, stopBtn, sendBtn, deleteBtn;
    final Handler h = new Handler(Looper.getMainLooper());
    boolean deleteArmed, resumed;
    int seen;            // ReportService.finished the card has already reacted to
    final Runnable tick = new Runnable() {
        public void run() { refresh(); if (resumed) h.postDelayed(this, 1000); }
    };

    Reports(MainActivity a) { this.a = a; seen = ReportService.finished; }

    LinearLayout build() {
        LinearLayout c = a.card();
        a.addTitle(c, R.string.card_report);
        c.addView(a.text(a.getString(R.string.rp_intro), 13f, R.color.text_secondary, false));
        access = a.text("", 13f, R.color.text_secondary, false);
        access.setPadding(0, a.dp(6), 0, 0);
        c.addView(access);
        status = a.text("", 15f, R.color.text_primary, true);
        status.setPadding(0, a.dp(8), 0, 0);
        c.addView(status);
        snapBtn = a.button(R.string.btn_rp_snap, v -> begin(ReportService.SNAP, 0));
        rec5Btn = a.button(R.string.btn_rp_rec5, v -> begin(ReportService.RECORD, 5));
        recBtn = a.button(R.string.btn_rp_rec, v -> begin(ReportService.RECORD, 0));
        stopBtn = a.button(R.string.btn_rp_stop, v -> { stopBtn.setEnabled(false); ReportService.stop(a); });
        sendBtn = a.button(R.string.btn_rp_send, v -> send());
        deleteBtn = a.button(R.string.btn_rp_delete, v -> {
            if (!deleteArmed) { deleteArmed = true; deleteBtn.setText(R.string.btn_rp_delete_confirm); return; }
            for (File f : ReportService.reports(a)) if (!f.delete()) Log.i(MainActivity.TAG, "cannot delete " + f);
            refresh();
        });
        for (Button b : new Button[] {stopBtn, sendBtn, snapBtn, rec5Btn, recBtn, deleteBtn}) a.addButton(c, b);
        TextView p = a.text(a.getString(R.string.rp_privacy), 12f, R.color.text_secondary, false);
        p.setPadding(0, a.dp(8), 0, 0);
        c.addView(p);
        refresh();
        checkAccess();
        return c;
    }

    void checkAccess() {
        new Thread(() -> {
            boolean root = ReportService.rootAllowed();
            boolean logs = a.checkSelfPermission("android.permission.READ_LOGS") == PackageManager.PERMISSION_GRANTED;
            a.runOnUiThread(() -> {
                access.setText(root ? R.string.rp_access_root : logs ? R.string.rp_access_rom : R.string.rp_access_none);
                access.setTextColor(a.getColor(root ? R.color.ok : logs ? R.color.text_secondary : R.color.warn));
            });
        }).start();
    }

    void onResume() {
        resumed = true;
        checkAccess();
        // a recording the phone's restart cut off: finish it now, with the records of that restart
        if (ReportService.unfinished(a)) ReportService.start(a, ReportService.RECOVER, 0);
        h.removeCallbacks(tick);
        h.post(tick);
    }

    void onPause() { resumed = false; h.removeCallbacks(tick); }

    void begin(String action, int minutes) {
        if (ReportService.phase != ReportService.IDLE) return;
        // the notification carries the Stop button; the recording also works without it
        if (a.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED && ReportService.RECORD.equals(action))
            a.requestPermissions(new String[] {"android.permission.POST_NOTIFICATIONS"}, 1);
        ReportService.start(a, action, minutes);
        h.postDelayed(this::refresh, 200);
    }

    static String time(long ms) { long s = Math.max(0, ms / 1000); return String.format(Locale.US, "%02d:%02d", s / 60, s % 60); }

    void refresh() {
        int ph = ReportService.phase;
        boolean idle = ph == ReportService.IDLE;
        File last = idle ? ReportService.lastReport(a) : null;
        for (Button b : new Button[] {snapBtn, rec5Btn, recBtn}) b.setVisibility(idle ? View.VISIBLE : View.GONE);
        stopBtn.setVisibility(ph == ReportService.RECORDING ? View.VISIBLE : View.GONE);
        if (ph != ReportService.RECORDING) stopBtn.setEnabled(true);
        sendBtn.setVisibility(last != null ? View.VISIBLE : View.GONE);
        deleteBtn.setVisibility(last != null ? View.VISIBLE : View.GONE);
        if (last == null) { deleteArmed = false; deleteBtn.setText(R.string.btn_rp_delete); }
        int color = R.color.text_primary;
        String s = "";
        if (ph == ReportService.PREPARING) s = a.getString(ReportService.recovering ? R.string.rp_recovering : R.string.rp_preparing);
        else if (ph == ReportService.RECORDING) {
            long now = SystemClock.elapsedRealtime();
            s = a.getString(R.string.rp_recording, time(now - ReportService.startedAt) + " / " + time(ReportService.endsAt - ReportService.startedAt));
            color = R.color.err;
        } else if (ph == ReportService.FINISHING) s = a.getString(ReportService.recovering ? R.string.rp_recovering : R.string.rp_finishing);
        else if (ReportService.error != null) {
            s = "space".equals(ReportService.error) ? a.getString(R.string.rp_err_space) : a.getString(R.string.rp_err, ReportService.error);
            color = R.color.err;
        } else if (last != null) {
            s = a.getString(R.string.rp_ready, last.getName(), Formatter.formatShortFileSize(a, last.length()));
            color = R.color.ok;
        }
        status.setText(s);
        status.setTextColor(a.getColor(color));
        status.setVisibility(s.isEmpty() ? View.GONE : View.VISIBLE);
        if (idle && seen != ReportService.finished) {
            seen = ReportService.finished;
            // the user is looking at the app and asked for this report: go straight on to sending it
            if (resumed && ReportService.error == null && !ReportService.recovering) send();
        }
    }

    void send() {
        File f = ReportService.lastReport(a);
        if (f == null) return;
        Uri u = LogProvider.uri(f);
        Intent i = new Intent(Intent.ACTION_SEND).setType("application/zip").putExtra(Intent.EXTRA_STREAM, u)
                .putExtra(Intent.EXTRA_SUBJECT, f.getName())
                .putExtra(Intent.EXTRA_TEXT, "Raito problem report: " + MainActivity.model() + ", ROM " + MainActivity.prop("ro.unica.version", "?")
                        + ", kernel " + MainActivity.kernelRelease())
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        i.setClipData(ClipData.newRawUri(f.getName(), u));
        try { a.startActivity(Intent.createChooser(i, a.getString(R.string.btn_rp_send)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)); }
        catch (Throwable t) { a.say("ERROR: cannot open the share sheet: " + t); }
    }
}
