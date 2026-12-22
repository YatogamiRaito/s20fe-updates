/*
 * The report page: save the log so far, or record while the problem happens, then send the zip through Android's
 * share sheet (Telegram, mail, ...). While a recording runs, the header is the recorder: the time, what to do, and
 * Stop. The work is done by ReportService; this only shows it.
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
import android.text.SpannableString;
import android.text.format.Formatter;
import android.text.style.RelativeSizeSpan;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.util.Locale;

final class Reports {
    final MainActivity a;
    Ui.Page page;
    LinearLayout ready, noRoot;
    TextView access, noRootText, file, note;
    /** BakaSU, the ROM's root manager. */
    static final String ROOT_MANAGER = "com.resukisu.resukisu";
    Button snapBtn, rec5Btn, recBtn, stopBtn, sendBtn, deleteBtn, rootBtn;
    final Handler h = new Handler(Looper.getMainLooper());
    boolean resumed, shareFailed;
    int shown = -1;      // the phase the header was built for
    int seen;            // ReportService.finished the card has already reacted to
    final Runnable tick = new Runnable() {
        public void run() { refresh(); if (resumed) h.postDelayed(this, 1000); }
    };

    Reports(MainActivity a) { this.a = a; seen = ReportService.finished; }

    Ui.Page build() {
        Ui ui = a.ui;
        page = ui.new Page(R.string.card_report, a.getString(R.string.rp_intro));
        rec5Btn = ui.button(R.string.btn_rp_rec5, Ui.HERO, v -> begin(ReportService.RECORD, 5));
        recBtn = ui.button(R.string.btn_rp_rec, Ui.GLASS, v -> begin(ReportService.RECORD, 0));
        snapBtn = ui.button(R.string.btn_rp_snap, Ui.GLASS, v -> begin(ReportService.SNAP, 0));
        stopBtn = ui.button(R.string.btn_rp_stop, Ui.HERO, v -> { stopBtn.setEnabled(false); ReportService.stop(a); });
        for (Button b : new Button[] {rec5Btn, recBtn, snapBtn, stopBtn}) ui.add(page.hero, b);

        note = page.note("");
        note.setTextColor(a.getColor(R.color.err));
        // without root the report lacks most of its detail: say so first, with the way to change it
        noRoot = ui.group();
        noRootText = ui.text("", 15f, R.color.text_primary, false);
        noRootText.setLineSpacing(0, 1.12f);
        noRoot.addView(noRootText);
        rootBtn = ui.button(R.string.btn_rp_open_root, Ui.FILLED, v -> {
            Intent i = a.getPackageManager().getLaunchIntentForPackage(ROOT_MANAGER);
            if (i != null) a.startActivity(i);
        });
        ui.add(noRoot, rootBtn);
        noRoot.setVisibility(View.GONE);
        page.add(noRoot);
        ready = ui.group();
        ui.title(ready, R.string.rp_note_ready);
        file = ui.text("", 13f, R.color.text_secondary, false);
        ready.addView(file, Ui.lp(ui.dp(2)));
        sendBtn = ui.button(R.string.btn_rp_send, Ui.FILLED, v -> send());
        ui.add(ready, sendBtn);
        deleteBtn = ui.button(R.string.btn_rp_delete, Ui.PLAIN, v -> {
            if (!Ui.confirmed(deleteBtn, R.string.btn_rp_delete_confirm)) return;
            for (File f : ReportService.reports(a)) if (!f.delete()) Log.i(MainActivity.TAG, "cannot delete " + f);
            refresh();
        });
        ready.addView(deleteBtn, Ui.lp(ui.dp(2)));
        page.add(ready);
        access = page.note("✓ " + a.getString(R.string.rp_access_root));
        access.setTextColor(a.getColor(R.color.ok));
        access.setVisibility(View.GONE);
        page.note(a.getString(R.string.rp_privacy));
        refresh();
        return page;
    }

    void checkAccess() {
        new Thread(() -> {
            boolean root = ReportService.rootAllowed();
            boolean logs = a.checkSelfPermission("android.permission.READ_LOGS") == PackageManager.PERMISSION_GRANTED;
            boolean manager = a.getPackageManager().getLaunchIntentForPackage(ROOT_MANAGER) != null;
            a.runOnUiThread(() -> {
                Ui.show(access, root);
                Ui.show(noRoot, !root);
                Ui.show(rootBtn, manager);
                noRootText.setText(logs ? R.string.rp_access_rom : R.string.rp_access_none);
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
        boolean idle = ph == ReportService.IDLE, rec = ph == ReportService.RECORDING;
        if (ph != shown) {
            shown = ph;
            for (Button b : new Button[] {rec5Btn, recBtn, snapBtn}) Ui.show(b, idle);
            Ui.show(stopBtn, rec);
            if (rec) stopBtn.setEnabled(true);
            page.waves.setMoving(rec);
            page.progress.setIndeterminate(true);
            Ui.show(page.progress, !idle && !rec);
            page.title.setTypeface(rec ? Ui.DIGITS : Ui.STRONG);
            page.title.setTextSize(rec ? 60f : 28f);
            // a screen reader must not read the clock out every second
            page.title.setAccessibilityLiveRegion(rec ? View.ACCESSIBILITY_LIVE_REGION_NONE : View.ACCESSIBILITY_LIVE_REGION_POLITE);
            if (idle) { page.title.setText(R.string.card_report); page.sub(a.getString(R.string.rp_intro)); }
            else if (rec) page.sub(a.getString(R.string.rp_note_recording));
            else {
                page.title.setText(R.string.card_report);
                page.sub(a.getString(ReportService.recovering ? R.string.rp_recovering : ph == ReportService.PREPARING ? R.string.rp_preparing : R.string.rp_finishing));
            }
            a.showTabs();
        }
        if (rec) {
            String now = time(SystemClock.elapsedRealtime() - ReportService.startedAt);
            SpannableString t = new SpannableString(now + "  / " + time(ReportService.endsAt - ReportService.startedAt));
            t.setSpan(new RelativeSizeSpan(0.36f), now.length(), t.length(), 0);
            page.title.setText(t);
        }
        File last = idle ? ReportService.lastReport(a) : null;
        Ui.show(ready, last != null);
        if (last != null) file.setText(last.getName() + "\n" + Formatter.formatShortFileSize(a, last.length()));
        else Ui.disarm(deleteBtn);
        String e = idle ? ReportService.error : null;
        if (e != null) note.setText("space".equals(e) ? a.getString(R.string.rp_err_space) : a.getString(R.string.rp_err, e));
        else if (!shareFailed) note.setText("");
        Ui.show(note, note.length() > 0);
        if (idle && seen != ReportService.finished) {
            seen = ReportService.finished;
            // the user is looking at the app and asked for this report: go straight on to sending it
            if (resumed && ReportService.error == null && !ReportService.recovering) send();
        }
    }

    void send() {
        File f = ReportService.lastReport(a);
        shareFailed = false;
        if (f == null) return;
        Uri u = LogProvider.uri(f);
        Intent i = new Intent(Intent.ACTION_SEND).setType("application/zip").putExtra(Intent.EXTRA_STREAM, u)
                .putExtra(Intent.EXTRA_SUBJECT, f.getName())
                .putExtra(Intent.EXTRA_TEXT, "Raito problem report: " + MainActivity.model() + ", ROM " + MainActivity.prop("ro.unica.version", "?")
                        + ", kernel " + MainActivity.kernelRelease())
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        i.setClipData(ClipData.newRawUri(f.getName(), u));
        try { a.startActivity(Intent.createChooser(i, a.getString(R.string.btn_rp_send)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)); }
        catch (Throwable t) { shareFailed = true; note.setText(a.getString(R.string.rp_err, t)); Ui.show(note, true); }
    }
}
