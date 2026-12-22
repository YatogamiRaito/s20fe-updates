/*
 * S20 FE updates.
 *
 * Reads a signed list (updates.json + updates.json.sig, ECDSA P-256) and offers two things:
 *
 *  - a kernel update: the newest kernel made for the installed ROM (ro.s20fe.rom_abi, ro.unica.version,
 *    model). It is downloaded to the unencrypted /cache partition, its SHA-256 is checked, a block map of
 *    it is written with FIEMAP and the phone reboots into recovery with --update_package=@/cache/recovery/block.map,
 *    so the recovery can install the zip without decrypting /data. The zip itself checks the model, the ROM,
 *    the security patch level and the battery again, backs up the current boot image and verifies what it wrote.
 *    Before the reboot the app also leaves last_kupdate-expect (sha256, size, kernel release of what it just
 *    downloaded); the recovery script refuses to write anything if the package it reads is not that one.
 *
 *  - an update of this app: the APK named in the list is downloaded, its SHA-256 is checked and it is
 *    installed with a PackageInstaller session (the system requires the same signing key).
 *
 * It also switches the ROM's thermal profile when the ROM supports it (ro.raito.thermal_profiles=1): the choice is
 * Settings.Global raito_thermal_profile ("cool" or "aggressive"), which the ROM's SDHMS reads when it starts, so the
 * phone restarts after a change. Writing it needs WRITE_SECURE_SETTINGS, granted by the ROM's privapp list.
 *
 * And it makes problem reports the user can send: see Reports and ReportService.
 */
package io.github.yatogamiraito.s20feupdates;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.app.PendingIntent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.os.BatteryManager;
import android.os.Bundle;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.content.pm.PackageManager;
import android.os.Build;
import android.provider.Settings;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.ViewGroup;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

public class MainActivity extends Activity {
    static final String TAG = "S20FEUpdates";
    // Where the signed list is read from when the ROM does not set ro.s20fe.ota_url.
    static final String DEFAULT_URL = Config.DEFAULT_URL;
    static final String CACHE_DEVICE = "/dev/block/bootdevice/by-name/cache";
    static final File DIR = new File("/cache/recovery");
    static final File ZIP = new File(DIR, "kupdate.zip");
    static final File PART = new File(DIR, "kupdate.zip.part");
    static final File MAP = new File(DIR, "block.map");
    static final File MAP_CHECK = new File(DIR, "block.map.chk");
    static final File UNCRYPT_FILE = new File(DIR, "uncrypt_file");
    // What the recovery script compares the package it reads with. Android's RecoverySystem.handleAftermath
    // deletes every file in /cache/recovery whose name does not start with "last_" when it boots, so the
    // recovery side writes (and reads) last_* names.
    static final File EXPECT = new File(DIR, "last_kupdate-expect");
    static final String[] RESULT_FILES = {
            "/cache/recovery/last_kupdate-result.txt", "/cache/recovery/last_kupdate-probe.txt",
            "/cache/recovery/kupdate-result.txt", "/cache/recovery/kupdate-probe.txt"};
    static final String APP_RESULT_ACTION = "io.github.yatogamiraito.s20feupdates.APP_INSTALL_RESULT";
    static final long MAX_APP_SIZE = 64L << 20;

    /** Writes the AOSP block map of zipFd (on the unencrypted /cache) to mapFd; ranges or a negative error. */
    static native int makeBlockMap(int zipFd, long size, int mapFd);

    static final String URL_PROJECT = "https://github.com/YatogamiRaito/s20fe-oneui9";
    static final String URL_KERNEL = "https://github.com/YatogamiRaito/s20fe-kernel";
    static final String URL_ISSUES = "https://github.com/YatogamiRaito/s20fe-oneui9/issues";

    SharedPreferences prefs;
    volatile JSONObject chosen;
    volatile JSONObject appUpdate;
    volatile boolean busy;
    volatile boolean errorShown;
    boolean armed;
    BroadcastReceiver appReceiver;
    float density = 1f;

    // thermal profile (see the header)
    static final String PROFILE_KEY = "raito_thermal_profile";
    static final String PROFILE_COOL = "cool", PROFILE_AGGRESSIVE = "aggressive";
    boolean profileArmed;
    // the test channel button is hidden unless the test channel is on or the logo is long-pressed
    boolean channelRevealed, channelArmed;

    // views
    TextView channelValue, statusLine, infoText, progressText, log, profileValue;
    ProgressBar progress;
    Button checkBtn, installBtn, appBtn, channelBtn, detailsBtn, aboutBtn, profileBtn;
    LinearLayout aboutCard, checkCard;
    Health health;
    Reports reports;
    static final String ACTION_SEND_REPORT = "io.github.yatogamiraito.s20feupdates.SEND_REPORT";
    static volatile boolean nativeLoaded;

    int dp(int v) { return Math.round(v * density); }

    TextView text(String s, float size, int colorRes, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(getColor(colorRes));
        if (bold) t.setTypeface(null, Typeface.BOLD);
        return t;
    }

    LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(16), dp(14), dp(16), dp(14));
        GradientDrawable g = new GradientDrawable();
        g.setColor(getColor(R.color.card));
        g.setCornerRadius(dp(20));
        c.setBackground(g);
        return c;
    }

    void addCard(LinearLayout parent, LinearLayout card) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(12));
        parent.addView(card, lp);
    }

    void addRow(LinearLayout card, int labelRes, String value) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        TextView l = text(getString(labelRes), 14f, R.color.text_secondary, false);
        TextView v = text(value, 14f, R.color.text_primary, false);
        v.setTextIsSelectable(true);
        row.addView(l, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.34f));
        row.addView(v, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.66f));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(3), 0, dp(3));
        card.addView(row, lp);
    }

    void addTitle(LinearLayout card, int res) {
        TextView t = text(getString(res), 16f, R.color.text_primary, true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(8));
        card.addView(t, lp);
    }

    Button button(int res, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(res);
        b.setOnClickListener(l);
        return b;
    }

    void addButton(LinearLayout card, Button b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(6), 0, 0);
        card.addView(b, lp);
    }

    void link(LinearLayout card, int res, final String url) {
        TextView t = text(getString(res), 15f, R.color.accent, false);
        t.setPadding(0, dp(8), 0, dp(8));
        t.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Throwable e) { Log.i(TAG, "no browser: " + e); }
            }
        });
        card.addView(t);
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setTitle(getString(R.string.app_name));
        density = getResources().getDisplayMetrics().density;
        prefs = getSharedPreferences("s20fe", 0);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(20), dp(16), dp(24));

        // header: logo + title + About
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.raito_logo);
        logo.setContentDescription(getString(R.string.logo_desc));
        logo.setOnLongClickListener(new View.OnLongClickListener() {
            public boolean onLongClick(View v) { channelRevealed = true; showChannel(); return true; }
        });
        head.addView(logo, new LinearLayout.LayoutParams(dp(44), dp(44)));
        TextView title = text(getString(R.string.app_name), 22f, R.color.text_primary, true);
        title.setPadding(dp(12), 0, 0, 0);
        head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        aboutBtn = button(R.string.btn_about, new View.OnClickListener() {
            public void onClick(View v) {
                aboutCard.setVisibility(aboutCard.isShown() ? View.GONE : View.VISIBLE);
            }
        });
        head.addView(aboutBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.setMargins(0, 0, 0, dp(12));
        root.addView(head, hlp);

        // About (hidden until the header button is tapped)
        aboutCard = card();
        addTitle(aboutCard, R.string.card_about);
        aboutCard.addView(text(getString(R.string.about_dev), 14f, R.color.text_primary, false));
        aboutCard.addView(text(getString(R.string.about_rom), 14f, R.color.text_primary, false));
        aboutCard.addView(text(getString(R.string.about_version, ownVersionName(), (int) ownVersionCode()), 14f, R.color.text_primary, false));
        aboutCard.addView(text(getString(R.string.about_license), 14f, R.color.text_secondary, false));
        aboutCard.addView(text(getString(R.string.about_thanks), 14f, R.color.text_secondary, false));
        link(aboutCard, R.string.link_project, URL_PROJECT);
        link(aboutCard, R.string.link_kernel, URL_KERNEL);
        link(aboutCard, R.string.link_issues, URL_ISSUES);
        addButton(aboutCard, button(R.string.btn_syscheck, new View.OnClickListener() {
            public void onClick(View v) { showSystemCheck(); }
        }));
        aboutCard.setVisibility(View.GONE);
        addCard(root, aboutCard);
        checkCard = card();
        checkCard.setVisibility(View.GONE);
        addCard(root, checkCard);

        // This device
        LinearLayout dev = card();
        addTitle(dev, R.string.card_device);
        addRow(dev, R.string.lbl_model, model());
        addRow(dev, R.string.lbl_firmware, prop("ro.boot.bootloader", "?"));
        addRow(dev, R.string.lbl_rom, prop("ro.unica.version", "?") + " (ABI " + prop("ro.s20fe.rom_abi", "-") + ")");
        addRow(dev, R.string.lbl_kernel, kernelRelease());
        addRow(dev, R.string.lbl_app, ownVersionName() + " (" + ownVersionCode() + ")");
        chChannelRow(dev);
        addCard(root, dev);

        // Health check (known problems; repair through the ROM's boot-time script)
        health = new Health(this);
        addCard(root, health.build());

        // Problem report: save or record the logs and send them
        reports = new Reports(this);
        addCard(root, reports.build());

        // Thermal profile, only on ROMs that read the setting
        if ("1".equals(prop("ro.raito.thermal_profiles", ""))) addCard(root, profileCard());

        // Updates
        LinearLayout upd = card();
        addTitle(upd, R.string.card_updates);
        statusLine = text(getString(R.string.status_idle), 15f, R.color.text_primary, false);
        upd.addView(statusLine);
        infoText = text("", 13f, R.color.text_secondary, false);
        infoText.setTextIsSelectable(true);
        infoText.setVisibility(View.GONE);
        upd.addView(infoText);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(1000);
        progress.setVisibility(View.GONE);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.setMargins(0, dp(10), 0, 0);
        upd.addView(progress, plp);
        progressText = text("", 13f, R.color.text_secondary, false);
        progressText.setVisibility(View.GONE);
        upd.addView(progressText);
        checkBtn = button(R.string.btn_check, new View.OnClickListener() { public void onClick(View v) { startCheck(); } });
        addButton(upd, checkBtn);
        installBtn = button(R.string.btn_install, new View.OnClickListener() {
            public void onClick(View v) {
                if (busy || chosen == null) return;
                if (!armed) {
                    armed = true;
                    installBtn.setText(R.string.btn_install_confirm);
                    return;
                }
                startInstall();
            }
        });
        installBtn.setVisibility(View.GONE);
        addButton(upd, installBtn);
        appBtn = button(R.string.btn_update_app, new View.OnClickListener() {
            public void onClick(View v) {
                if (busy || appUpdate == null) return;
                startAppInstall();
            }
        });
        appBtn.setVisibility(View.GONE);
        addButton(upd, appBtn);
        channelBtn = button(R.string.btn_to_test, new View.OnClickListener() {
            public void onClick(View v) {
                if (busy) return;
                // going to the test channel takes a second tap: its updates are not tested yet
                if (!testChannel() && !channelArmed) { channelArmed = true; channelBtn.setText(R.string.btn_to_test_confirm); return; }
                channelArmed = false;
                prefs.edit().putBoolean("test", !testChannel()).apply();
                showChannel();
                chosen = null;
                appUpdate = null;
                installBtn.setVisibility(View.GONE);
                appBtn.setVisibility(View.GONE);
                infoText.setVisibility(View.GONE);
                setStatus(getString(R.string.status_idle), R.color.text_primary);
            }
        });
        addButton(upd, channelBtn);
        showChannel();
        detailsBtn = button(R.string.details_show, new View.OnClickListener() {
            public void onClick(View v) {
                boolean show = !log.isShown();
                log.setVisibility(show ? View.VISIBLE : View.GONE);
                detailsBtn.setText(show ? R.string.details_hide : R.string.details_show);
            }
        });
        addButton(upd, detailsBtn);
        log = text("", 12f, R.color.text_secondary, false);
        log.setTextIsSelectable(true);
        log.setVisibility(View.GONE);
        upd.addView(log);
        addCard(root, upd);

        // Last install result
        if (!busy) { PART.delete(); }
        addCard(root, resultCard());

        ScrollView sv = new ScrollView(this);
        sv.setFitsSystemWindows(true);
        sv.setBackgroundColor(getColor(R.color.bg));
        sv.addView(root);
        setContentView(sv);
        say("App: " + ownVersionName() + " (" + ownVersionCode() + ")");
        if (b == null && ACTION_SEND_REPORT.equals(getIntent().getAction())) reports.send();
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if (ACTION_SEND_REPORT.equals(i.getAction())) reports.send();
    }

    @Override
    protected void onResume() { super.onResume(); reports.onResume(); }

    @Override
    protected void onPause() { super.onPause(); reports.onPause(); }

    void chChannelRow(LinearLayout dev) {
        channelValue = text("", 14f, R.color.text_primary, false);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(text(getString(R.string.lbl_channel), 14f, R.color.text_secondary, false),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.34f));
        row.addView(channelValue, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.66f));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(3), 0, dp(3));
        dev.addView(row, lp);
    }

    /** The recovery's results, one coloured line per message, with a colour strip for the overall outcome. */
    LinearLayout resultCard() {
        LinearLayout card = card();
        addTitle(card, R.string.card_result);
        String mine = prefs.getString("install_id", "");
        boolean any = false, anyErr = false, anyOk = false;
        for (String f : RESULT_FILES) {
            String s = readSmall(new File(f));
            if (s == null || s.trim().isEmpty()) continue;
            any = true;
            String id = lineValue(s, "install_id");
            String who = id.isEmpty() ? "" : (id.equals(mine) ? " · " + getString(R.string.result_mine) : " · " + getString(R.string.result_older));
            card.addView(text(new File(f).getName() + who, 12f, R.color.text_secondary, false));
            for (String line : s.trim().split("\n")) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("****") || line.startsWith("install_id=")) continue;
                int color = R.color.text_primary;
                String low = line.toLowerCase();
                String mark = "  ";
                if (low.startsWith("error") || line.startsWith("!!!") || low.contains("restore failed")) { color = R.color.err; mark = "✗ "; anyErr = true; }
                else if (low.contains("kernel installed") || low.contains("installed by recovery") || low.contains("matches the app")) { color = R.color.ok; mark = "✓ "; anyOk = true; }
                else if (low.startsWith("nothing was written") || low.startsWith("no expectation") || low.contains("already installed") || low.startsWith("note")) { color = R.color.warn; mark = "! "; }
                TextView t = text(mark + line, 13f, color, false);
                t.setTextIsSelectable(true);
                card.addView(t);
            }
        }
        if (!any) card.addView(text(getString(R.string.result_none), 14f, R.color.text_secondary, false));
        int strip = anyErr ? R.color.err : (anyOk ? R.color.ok : R.color.neutral);
        View bar = new View(this);
        bar.setBackgroundColor(getColor(strip));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4));
        blp.setMargins(0, dp(10), 0, 0);
        card.addView(bar, blp);
        return card;
    }

    boolean testChannel() { return prefs.getBoolean("test", false); }

    void showChannel() {
        channelValue.setText(testChannel() ? R.string.channel_test : R.string.channel_stable);
        channelValue.setTextColor(getColor(testChannel() ? R.color.warn : R.color.text_primary));
        channelBtn.setText(testChannel() ? R.string.btn_to_stable : R.string.btn_to_test);
        // someone on the test channel must always be able to go back
        channelBtn.setVisibility(testChannel() || channelRevealed ? View.VISIBLE : View.GONE);
    }

    // ---------------------------------------------------------------- thermal profile

    /** The stored profile: "aggressive" or "cool" (anything else, or no value, is cool). */
    String profileSelected() {
        try { return PROFILE_AGGRESSIVE.equals(Settings.Global.getString(getContentResolver(), PROFILE_KEY)) ? PROFILE_AGGRESSIVE : PROFILE_COOL; }
        catch (Throwable t) { return PROFILE_COOL; }
    }

    int bootCount() {
        try { return Settings.Global.getInt(getContentResolver(), "boot_count", -1); } catch (Throwable t) { return -1; }
    }

    /** What SDHMS loaded at this boot: the stored value, unless it was changed during this boot. */
    String profileActive() {
        String sel = profileSelected();
        int boot = bootCount();
        if (boot >= 0 && prefs.getInt("profile_boot", -2) == boot) return prefs.getString("profile_prev", sel);
        return sel;
    }

    LinearLayout profileCard() {
        LinearLayout c = card();
        addTitle(c, R.string.card_profile);
        c.addView(text(getString(R.string.profile_explain), 13f, R.color.text_secondary, false));
        profileValue = text("", 15f, R.color.text_primary, true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(8), 0, 0);
        c.addView(profileValue, lp);
        profileBtn = button(R.string.btn_profile_aggressive, new View.OnClickListener() {
            public void onClick(View v) {
                if (busy) return;
                if (!profileArmed) { profileArmed = true; profileBtn.setText(R.string.btn_profile_confirm); return; }
                profileArmed = false;
                switchProfile();
            }
        });
        addButton(c, profileBtn);
        if (checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") != 0) {
            profileBtn.setVisibility(View.GONE);
            c.addView(text(getString(R.string.profile_no_permission), 13f, R.color.warn, false));
        }
        showProfile();
        return c;
    }

    void showProfile() {
        String sel = profileSelected(), act = profileActive();
        int selName = PROFILE_AGGRESSIVE.equals(sel) ? R.string.profile_aggressive : R.string.profile_cool;
        profileValue.setText(sel.equals(act) ? getString(R.string.profile_active, getString(selName))
                : getString(R.string.profile_pending, getString(selName)));
        profileBtn.setText(PROFILE_AGGRESSIVE.equals(sel) ? R.string.btn_profile_cool : R.string.btn_profile_aggressive);
    }

    /** Stores the other profile and restarts; SDHMS reads the value when it starts. */
    void switchProfile() {
        String before = profileSelected();
        String next = PROFILE_AGGRESSIVE.equals(before) ? PROFILE_COOL : PROFILE_AGGRESSIVE;
        int boot = bootCount();
        // remember what this boot is running, the first time it is changed during this boot
        if (prefs.getInt("profile_boot", -2) != boot) prefs.edit().putInt("profile_boot", boot).putString("profile_prev", before).commit();
        boolean ok;
        try { ok = Settings.Global.putString(getContentResolver(), PROFILE_KEY, next) && next.equals(profileSelected()); }
        catch (Throwable t) { say("Thermal profile: cannot save it: " + t); ok = false; }
        if (!ok) { setStatus(getString(R.string.err_profile), R.color.err); showProfile(); return; }
        showProfile();
        if (next.equals(profileActive())) { say("Thermal profile set back to " + next + ", the one running now: no restart needed."); return; }
        say("Thermal profile set to " + next + "; restarting.");
        try {
            getSystemService(PowerManager.class).reboot(null);
        } catch (Throwable t) {
            Log.i(TAG, "reboot failed: " + t + (t.getCause() != null ? " / " + t.getCause() : ""));
        }
        setStatus(getString(R.string.status_profile_restart), R.color.warn);
    }

    /** Technical log (the "details" text) and, for errors, a clear one-sentence message in the Updates card. */
    void say(final String s) {
        Log.i(TAG, s);
        runOnUiThread(new Runnable() { public void run() { log.append(s + "\n"); } });
        if (s.startsWith("ERROR:")) { errorShown = true; showError(s); }
    }

    void showError(String technical) {
        String low = technical.toLowerCase();
        int r = R.string.err_generic;
        if (low.contains("battery")) r = R.string.err_battery;
        else if (low.contains("free space")) r = R.string.err_space;
        else if (low.contains("signature")) r = R.string.err_signature;
        else if (low.contains("damaged")) r = R.string.err_download;
        else if (low.contains("unknownhost") || low.contains("http ") || low.contains("timeout") || low.contains("connect")) r = R.string.err_network;
        setStatus(getString(r), R.color.err);
    }

    void setStatus(final String msg, final int colorRes) {
        runOnUiThread(new Runnable() {
            public void run() { statusLine.setText(msg); statusLine.setTextColor(getColor(colorRes)); }
        });
    }

    void setInfo(final String msg) {
        runOnUiThread(new Runnable() {
            public void run() { infoText.setText(msg); infoText.setVisibility(msg.isEmpty() ? View.GONE : View.VISIBLE); }
        });
    }

    /** A stage with an indeterminate bar. */
    void stage(final int res) {
        setStatus(getString(res), R.color.text_primary);
        runOnUiThread(new Runnable() {
            public void run() { progress.setIndeterminate(true); progress.setVisibility(View.VISIBLE); progressText.setVisibility(View.GONE); }
        });
    }

    /** Real download progress. */
    void progress(final long got, final long size) {
        final int per = size > 0 ? (int) (got * 1000 / size) : 0;
        runOnUiThread(new Runnable() {
            public void run() {
                progress.setIndeterminate(false);
                progress.setMax(1000);
                progress.setProgress(per);
                progress.setVisibility(View.VISIBLE);
                progressText.setText(getString(R.string.progress_fmt, per / 10, (int) (got >> 20), (int) (size >> 20)));
                progressText.setVisibility(View.VISIBLE);
            }
        });
    }

    void ui(final boolean busyNow, final boolean canInstall) {
        busy = busyNow;
        runOnUiThread(new Runnable() {
            public void run() {
                checkBtn.setEnabled(!busyNow);
                channelBtn.setEnabled(!busyNow);
                installBtn.setEnabled(!busyNow && canInstall);
                installBtn.setVisibility(canInstall ? View.VISIBLE : View.GONE);
                appBtn.setEnabled(!busyNow && appUpdate != null);
                appBtn.setVisibility(appUpdate != null ? View.VISIBLE : View.GONE);
                if (!busyNow) { progress.setVisibility(View.GONE); progressText.setVisibility(View.GONE); }
                if (!canInstall) { armed = false; installBtn.setText(R.string.btn_install); }
            }
        });
    }

    // ---------------------------------------------------------------- check

    void startCheck() {
        errorShown = false;
        ui(true, false);
        stage(R.string.stage_checking);
        new Thread(new Runnable() {
            public void run() {
                boolean ok = false;
                try { ok = check(); } catch (Throwable t) { Log.e(TAG, "failed", t); say("ERROR: " + t); }
                if (!errorShown) summarize();
                ui(false, ok);
            }
        }).start();
    }

    /** One-line outcome and the installed/available versions after a check. */
    void summarize() {
        JSONObject k = chosen, a = appUpdate;
        StringBuilder sb = new StringBuilder();
        if (k != null) {
            sb.append(getString(R.string.info_installed, kernelRelease())).append('\n');
            sb.append(getString(R.string.info_available, k.optString("kernel_release", "?")));
            String n = k.optString("notes", "");
            if (!n.isEmpty()) sb.append("\n\n").append(n);
            setStatus(getString(R.string.status_kernel_available), R.color.accent);
        } else if (a != null) {
            sb.append(getString(R.string.info_installed, ownVersionName())).append('\n');
            sb.append(getString(R.string.info_available, a.optString("version_name", "?")));
            String n = a.optString("notes", "");
            if (!n.isEmpty()) sb.append("\n\n").append(n);
            setStatus(getString(R.string.status_app_available), R.color.accent);
        } else {
            setStatus(getString(R.string.status_uptodate), R.color.ok);
        }
        setInfo(sb.toString());
    }

    boolean check() throws Exception {
        chosen = null;
        appUpdate = null;
        String url = prop("ro.s20fe.ota_url", DEFAULT_URL);
        say("Checking " + url);
        byte[] list = get(url, 1 << 20);
        byte[] sig = get(url + ".sig", 4096);
        if (!Util.verify(Config.OTA_PUBKEY, list, sig)) { say("ERROR: the update list signature is not valid. Nothing will be installed."); return false; }
        JSONObject m = new JSONObject(new String(list, StandardCharsets.UTF_8));
        if (m.optInt("format", 0) != 1) { say("ERROR: unknown list format; update this app."); return false; }
        long serial = m.getLong("serial");
        long seen = prefs.getLong("serial", 0);
        if (serial < seen) { say("ERROR: this list (" + serial + ") is older than one already seen (" + seen + ")."); return false; }
        prefs.edit().putLong("serial", serial).apply();

        String rom = prop("ro.unica.version", "");
        int abi = parseInt(prop("ro.s20fe.rom_abi", "0"));
        String model = prop("ro.boot.bootloader", "");
        boolean test = testChannel();

        pickApp(m.optJSONObject("app"), abi, test);

        JSONArray ks = m.getJSONArray("kernels");
        JSONObject best = null;
        for (int i = 0; i < ks.length(); i++) {
            JSONObject k = ks.getJSONObject(i);
            if (k.optBoolean("withdrawn", false)) continue;
            if (!channelAllowed(k.optString("channel", "stable"), test)) continue;
            if (!model.startsWith(k.optString("model_prefix", "G780G"))) continue;
            if (abi < k.optInt("rom_abi_min", 1) || abi > k.optInt("rom_abi_max", 1)) continue;
            // Only entries that name this ROM version: an entry without "roms" would match every ROM,
            // future ones too, and stay "available" until its kernel is installed (a probe never is).
            JSONArray roms = k.optJSONArray("roms");
            if (roms == null || roms.length() == 0) continue;
            boolean hit = false;
            for (int j = 0; j < roms.length(); j++) if (roms.getString(j).equals(rom)) hit = true;
            if (!hit) continue;
            if (best == null || k.getLong("seq") > best.getLong("seq")) best = k;
        }
        if (best == null) { say("No kernel update is published for this ROM (" + rom + ", ABI " + abi + ")."); return false; }
        if (!Util.isSha256Hex(best.getString("sha256")) || !best.getString("url").startsWith("https://")) {
            say("ERROR: the list entry for " + best.getString("name") + " is malformed; nothing will be installed.");
            return false;
        }
        String cur = kernelRelease();
        say("Newest for this ROM: " + best.getString("name") + "\n  " + best.getString("kernel_release"));
        if (best.getString("kernel_release").equals(cur)) { say("This kernel is already installed. You are up to date."); return false; }
        say(String.format("Size: %.1f MB, channel: %s", best.getLong("size") / 1048576.0, best.optString("channel", "stable")));
        String notes = best.optString("notes", "");
        if (!notes.isEmpty()) say("\n" + notes + "\n");
        if (best.optBoolean("backup_advised", false))
            say("This update touches storage or encryption code: a backup is advised before installing.");
        say("Installing reboots the phone into recovery, writes the kernel and restarts. Your data is not touched.");
        chosen = best;
        return true;
    }

    static boolean channelAllowed(String ch, boolean test) {
        return ch.equals("stable") || (test && ch.equals("test"));
    }

    /** Remembers the list's "app" record in appUpdate when it is newer than this app and made for this ROM. */
    void pickApp(JSONObject a, int abi, boolean test) {
        if (a == null) return;
        try {
            if (a.optBoolean("withdrawn", false)) return;
            if (!channelAllowed(a.optString("channel", "stable"), test)) return;
            long vc = a.getLong("version_code");
            String name = a.optString("version_name", String.valueOf(vc));
            long mine = ownVersionCode();
            if (vc <= mine) { say("The app is up to date (" + ownVersionName() + ")."); return; }
            if (abi < a.optInt("min_rom_abi", 0)) {
                say("App " + name + " needs a newer ROM (kernel ABI " + a.optInt("min_rom_abi", 0) + "); this ROM has " + abi + ".");
                return;
            }
            long size = a.getLong("size");
            if (!Util.isSha256Hex(a.getString("sha256")) || !a.getString("url").startsWith("https://") || size <= 0 || size > MAX_APP_SIZE) {
                say("ERROR: the list entry for the app update is malformed; ignoring it.");
                return;
            }
            say(String.format("App update available: %s (%d), %.1f MB", name, vc, size / 1048576.0));
            String notes = a.optString("notes", "");
            if (!notes.isEmpty()) say(notes);
            appUpdate = a;
        } catch (Throwable t) {
            say("ERROR: the app update entry cannot be read: " + t);
        }
    }

    // ---------------------------------------------------------------- kernel install

    void startInstall() {
        final JSONObject k = chosen;
        errorShown = false;
        ui(true, false);
        new Thread(new Runnable() {
            public void run() {
                boolean armed = false;
                try { armed = install(k); } catch (Throwable t) { Log.e(TAG, "failed", t); say("ERROR: " + t); }
                // Once the recovery command is stored the next restart installs the update, which
                // reads the zip through the block map: keep all of it until then.
                if (!armed) { ZIP.delete(); PART.delete(); MAP.delete(); MAP_CHECK.delete(); EXPECT.delete(); }
                ui(false, false);
            }
        }).start();
    }

    /** Deletes f; fails when it is still there afterwards (a stale map or package must never be left behind). */
    static void mustDelete(File f) throws IOException {
        if (f.exists() && !f.delete() && f.exists()) throw new IOException("cannot remove the old " + f.getName());
        if (f.exists()) throw new IOException("the old " + f.getName() + " is still there");
    }

    /** Returns true once the recovery command is stored (the update installs on the next restart). */
    boolean install(JSONObject k) throws Exception {
        BatteryManager bm = (BatteryManager) getSystemService("batterymanager");
        int cap = bm.getIntProperty(4); // BATTERY_PROPERTY_CAPACITY
        // BatteryManager.isCharging() answered false while the phone charged from USB; the battery
        // status property follows the charger directly (2 = charging, 5 = full).
        int status = bm.getIntProperty(6); // BATTERY_PROPERTY_STATUS
        boolean charging = status == 2 || status == 5;
        if (cap < 30 && !charging) { say("ERROR: battery is at " + cap + "%; charge it to 30% or connect the charger."); return false; }
        long size = k.getLong("size");
        String wantSha = k.getString("sha256").toLowerCase();
        String release = k.getString("kernel_release");
        if (DIR.getUsableSpace() < size + (16L << 20)) { say("ERROR: not enough free space in /cache."); return false; }

        // Everything an earlier install may have left must be gone before the new package exists: a block
        // map of an older package would make the recovery install that one. Failing to remove any of them
        // stops the install here, before anything is downloaded.
        mustDelete(EXPECT);
        mustDelete(MAP);
        mustDelete(MAP_CHECK);
        mustDelete(ZIP);
        mustDelete(PART);
        mustDelete(UNCRYPT_FILE);
        // the last_* results survive every boot; an install refused before its script runs would
        // otherwise show the previous run's result as its own (the install id below also tells them apart)
        for (String f : RESULT_FILES) {
            File rf = new File(f);
            if (rf.exists() && !rf.delete() && rf.exists()) say("Note: cannot remove the old result " + rf.getName() + "; results carry an install id.");
        }

        say("Downloading " + k.getString("url"));
        stage(R.string.stage_downloading);
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        HttpURLConnection c = open(k.getString("url"));
        long got = 0, step = 0;
        try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(PART)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                md.update(buf, 0, n);
                got += n;
                if (got > size) throw new IOException("download is larger than announced");
                progress(got, size);
                if (got - step >= (8L << 20)) { step = got; say("  " + (got >> 20) + " / " + (size >> 20) + " MB"); }
            }
            ((FileOutputStream) out).getFD().sync();
        } finally { c.disconnect(); }
        stage(R.string.stage_verifying);
        String sha = Util.hex(md.digest());
        if (got != size || !sha.equals(wantSha)) {
            say("ERROR: download is damaged (size " + got + ", sha256 " + sha + "). Try again.");
            return false;
        }
        if (!PART.renameTo(ZIP)) throw new IOException("cannot rename the download");
        ZIP.setReadable(true, false);
        if (ZIP.length() != size) throw new IOException("the package on /cache has " + ZIP.length() + " bytes, expected " + size);
        say("Download verified (sha256 " + sha.substring(0, 16) + "...).");

        // uncrypt maps only files under /data, so the block map of the /cache copy is made here (FIEMAP).
        stage(R.string.stage_preparing);
        say("Preparing the recovery block map...");
        int ranges;
        try {
            System.loadLibrary("kupdate_map");
            nativeLoaded = true;
            ranges = writeMap(MAP);
        } catch (Throwable t) {
            say("ERROR: cannot make the block map (" + t + "); nothing was changed.");
            return false;
        }
        if (ranges <= 0 || MAP.length() == 0) { say("ERROR: block map failed (" + ranges + "); nothing was changed."); return false; }
        MAP.setReadable(true, false);

        // The map must describe THIS package: check it against the file, and against a second, independent
        // reading of the file's extents.
        String mapText = readFile(MAP, 16384);
        String bad = Util.checkMap(mapText, ZIP.length(), CACHE_DEVICE);
        if (bad != null) { say("ERROR: the block map is not usable (" + bad + "); nothing was changed."); return false; }
        int ranges2 = writeMap(MAP_CHECK);
        String again = readFile(MAP_CHECK, 16384);
        MAP_CHECK.delete();
        if (ranges2 != ranges || !mapText.equals(again)) {
            say("ERROR: the file's blocks changed while the map was made; nothing was changed. Try again.");
            return false;
        }
        say("Block map ready (" + ranges + " range" + (ranges == 1 ? "" : "s") + ", " + ZIP.length() + " bytes).");

        // announce to the recovery script what it must find
        String id = Long.toHexString(System.currentTimeMillis()) + Long.toHexString(new SecureRandom().nextLong() & 0xffffffffL);
        String expect = "id=" + id + "\nsha256=" + wantSha + "\nsize=" + size + "\nkernel_release=" + release + "\n";
        try (FileOutputStream eo = new FileOutputStream(EXPECT)) {
            eo.write(expect.getBytes(StandardCharsets.UTF_8));
            eo.getFD().sync();
        }
        EXPECT.setReadable(true, false);
        if (!expect.equals(readFile(EXPECT, 4096))) { say("ERROR: cannot store what the recovery should expect; nothing was changed."); return false; }
        prefs.edit().putString("install_id", id).commit();

        Object svc = recoveryService();
        Object set = method(svc, "setupBcb", 1).invoke(svc, "--update_package=@/cache/recovery/block.map\n--locale=en-US\n");
        if (!Boolean.TRUE.equals(set)) { say("ERROR: cannot store the recovery command; nothing was changed."); return false; }
        say("Recovery command stored (install " + id + "). Rebooting into recovery to install...");
        stage(R.string.stage_rebooting);
        try {
            getSystemService(PowerManager.class).reboot("recovery");
        } catch (Throwable t) {
            Log.i(TAG, "reboot failed: " + t + (t.getCause() != null ? " / " + t.getCause() : ""));
        }
        // reboot() returns only if it was refused (REBOOT is granted by the ROM's privapp list).
        say("The phone could not restart by itself. Restart it now (power menu > Restart):"
                + " it boots into recovery and installs the update.");
        setStatus(getString(R.string.status_manual_restart), R.color.warn);
        return true;
    }

    /** Writes the block map of ZIP to out (replacing it); returns the number of ranges. */
    int writeMap(File out) throws IOException {
        try (ParcelFileDescriptor z = ParcelFileDescriptor.open(ZIP, ParcelFileDescriptor.MODE_READ_ONLY);
             ParcelFileDescriptor m = ParcelFileDescriptor.open(out, ParcelFileDescriptor.MODE_WRITE_ONLY
                     | ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_TRUNCATE)) {
            return makeBlockMap(z.getFd(), ZIP.length(), m.getFd());
        }
    }

    Object recoveryService() throws Exception {
        Object rs = getSystemService("recovery");
        Field f = rs.getClass().getDeclaredField("mService");
        f.setAccessible(true);
        return f.get(rs);
    }

    static Method method(Object o, String name, int args) throws NoSuchMethodException {
        for (Method m : o.getClass().getMethods())
            if (m.getName().equals(name) && m.getParameterTypes().length == args) return m;
        throw new NoSuchMethodException(name);
    }

    // ---------------------------------------------------------------- system check

    /**
     * Checks, without changing anything, every non-public Android interface and privilege the app relies on, so a
     * new Android version or ROM that breaks one shows here instead of as a silent failure during an update.
     * It never calls setupBcb or reboot: it only looks the methods up.
     */
    void showSystemCheck() {
        checkCard.removeAllViews();
        addTitle(checkCard, R.string.card_syscheck);
        int ok = 0, all = 0;
        String[][] perms = {
            {"android.permission.REBOOT", "restart"},
            {"android.permission.RECOVERY", "recovery command"},
            {"android.permission.ACCESS_CACHE_FILESYSTEM", "/cache"},
            {"android.permission.WRITE_SECURE_SETTINGS", "thermal profile"},
            {"android.permission.UPDATE_PACKAGES_WITHOUT_USER_ACTION", "app update"},
            {"android.permission.READ_LOGS", "problem report without root"},
            {"android.permission.DUMP", "problem report without root"},
        };
        for (String[] p : perms) {
            boolean g = checkSelfPermission(p[0]) == PackageManager.PERMISSION_GRANTED;
            all++; if (g) ok++;
            checkRow(p[0].substring(p[0].lastIndexOf('.') + 1) + " (" + p[1] + ")", g, null);
        }
        String err = null;
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            String v = (String) sp.getMethod("get", String.class, String.class).invoke(null, "ro.build.version.sdk", "");
            if (v == null || v.isEmpty()) err = "empty";
        } catch (Throwable t) { err = t.toString(); }
        all++; if (err == null) ok++;
        checkRow("android.os.SystemProperties.get (hidden)", err == null, err);
        err = null;
        try {
            Object svc = recoveryService();
            if (svc == null) err = "no recovery service";
            else method(svc, "setupBcb", 1);
        } catch (Throwable t) { err = t.toString(); }
        all++; if (err == null) ok++;
        checkRow("RecoverySystem.mService.setupBcb (hidden)", err == null, err);
        err = null;
        try {
            if (!nativeLoaded) System.loadLibrary("kupdate_map");
            nativeLoaded = true;
        } catch (Throwable t) { err = t.toString(); }
        all++; if (err == null) ok++;
        checkRow("libkupdate_map.so (block map)", err == null, err);
        File rec = new File("/cache/recovery");
        boolean w = rec.isDirectory() && rec.canWrite();
        all++; if (w) ok++;
        checkRow("/cache/recovery writable", w, w ? null : (rec.exists() ? "not writable" : "missing"));
        boolean abi = !"-".equals(prop("ro.s20fe.rom_abi", "-"));
        all++; if (abi) ok++;
        checkRow("ro.s20fe.rom_abi", abi, abi ? null : "not set by this ROM");
        checkCard.addView(text(getString(R.string.chk_summary, ok, all) + "  (Android SDK " + Build.VERSION.SDK_INT
                + ", target " + getApplicationInfo().targetSdkVersion + ")", 13f, R.color.text_secondary, false));
        say("System check: " + ok + "/" + all);
        checkCard.setVisibility(View.VISIBLE);
    }

    void checkRow(String what, boolean good, String why) {
        TextView t = text((good ? "\u2713 " : "\u2717 ") + what + (good ? "" : ": " + getString(R.string.chk_missing)
                + (why != null ? " (" + why + ")" : "")), 13f, good ? R.color.ok : R.color.err, false);
        t.setTextIsSelectable(true);
        t.setPadding(0, dp(2), 0, dp(2));
        checkCard.addView(t);
    }

    // ---------------------------------------------------------------- app install

    void startAppInstall() {
        final JSONObject a = appUpdate;
        errorShown = false;
        ui(true, false);
        new Thread(new Runnable() {
            public void run() {
                boolean committed = false;
                try { committed = installApp(a); } catch (Throwable t) { Log.e(TAG, "failed", t); say("ERROR: " + t); }
                // after a commit the session reports back to appReceiver, which ends the busy state
                if (!committed) ui(false, chosen != null);
            }
        }).start();
    }

    /** Downloads the APK into a PackageInstaller session, checks its SHA-256 and commits. True once committed. */
    boolean installApp(JSONObject a) throws Exception {
        long size = a.getLong("size");
        String wantSha = a.getString("sha256").toLowerCase();
        PackageInstaller pi = getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        p.setAppPackageName(getPackageName());
        p.setSize(size);
        p.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        int id = pi.createSession(p);
        PackageInstaller.Session s = pi.openSession(id);
        boolean committed = false;
        try {
            say("Downloading " + a.getString("url"));
            stage(R.string.stage_downloading);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            HttpURLConnection c = open(a.getString("url"));
            long got = 0;
            try (InputStream in = c.getInputStream(); OutputStream out = s.openWrite("base.apk", 0, size)) {
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    md.update(buf, 0, n);
                    got += n;
                    if (got > size) throw new IOException("download is larger than announced");
                    progress(got, size);
                }
                s.fsync(out);
            } finally { c.disconnect(); }
            stage(R.string.stage_verifying);
            String sha = Util.hex(md.digest());
            if (got != size || !sha.equals(wantSha)) {
                say("ERROR: the app download is damaged (size " + got + ", sha256 " + sha + "). Nothing was installed.");
                return false;
            }
            say("Download verified (sha256 " + sha.substring(0, 16) + "...). Installing the app...");
            stage(R.string.stage_installing_app);
            registerAppReceiver();
            PendingIntent pend = PendingIntent.getBroadcast(this, id,
                    new Intent(APP_RESULT_ACTION).setPackage(getPackageName()),
                    PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            s.commit(pend.getIntentSender());
            committed = true;
            return true;
        } finally {
            if (!committed) s.abandon();
            s.close();
        }
    }

    void registerAppReceiver() {
        if (appReceiver != null) return;
        appReceiver = new BroadcastReceiver() {
            public void onReceive(Context ctx, Intent i) {
                int st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -999);
                String msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    // the system wants the user to confirm (no INSTALL_PACKAGES, or "unknown apps" not allowed yet)
                    Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
                    if (confirm != null) {
                        confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        say("Android asks you to confirm the update.");
                        startActivity(confirm);
                    }
                    return;
                }
                if (st == PackageInstaller.STATUS_SUCCESS) { say("The app was updated. Open it again to use the new version."); setStatus(getString(R.string.status_uptodate), R.color.ok); }
                else say("The app was not updated (status " + st + (msg != null ? ": " + msg : "") + ").");
                unregisterReceiver(this);
                appReceiver = null;
                ui(false, chosen != null);
            }
        };
        registerReceiver(appReceiver, new IntentFilter(APP_RESULT_ACTION), Context.RECEIVER_NOT_EXPORTED);
    }

    // ---------------------------------------------------------------- helpers

    long ownVersionCode() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).getLongVersionCode(); }
        catch (Throwable t) { return 0; }
    }

    String ownVersionName() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
        catch (Throwable t) { return "?"; }
    }

    static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(20000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", "S20FE-Updates/2");
        c.setRequestProperty("Cache-Control", "no-cache");
        int code = c.getResponseCode();
        if (code != 200) { c.disconnect(); throw new IOException("HTTP " + code + " for " + url); }
        return c;
    }

    static byte[] get(String url, int max) throws IOException {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                b.write(buf, 0, n);
                if (b.size() > max) throw new IOException("response too large: " + url);
            }
            return b.toByteArray();
        } finally { c.disconnect(); }
    }

    /**
     * The phone's model. The ROM ships one vendor (the SM-G780G's) for both supported models, so
     * ro.product.vendor.model says SM-G780G on a SM-G781B too. The bootloader version names the real model
     * (G780GXX..., G781BXX...); the bootloader's em.model comes next, the vendor's model last.
     */
    static String model() {
        String bl = prop("ro.boot.bootloader", "");
        if (bl.startsWith("G780G")) return "SM-G780G";
        if (bl.startsWith("G781B")) return "SM-G781B";
        return prop("ro.boot.em.model", prop("ro.product.vendor.model", "?"));
    }

    static String prop(String key, String def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            String v = (String) sp.getMethod("get", String.class, String.class).invoke(null, key, def);
            return v == null || v.isEmpty() ? def : v;
        } catch (Throwable t) { return def; }
    }

    static String kernelRelease() {
        // apps may not read /proc/version; the runtime keeps uname's release in os.version
        String v = System.getProperty("os.version");
        return v == null || v.isEmpty() ? "?" : v.trim();
    }

    /** The first 4 KiB of a small text file, or null if it cannot be read. */
    static String readSmall(File f) {
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[4096];
            int n = in.read(b);
            return n > 0 ? new String(b, 0, n, StandardCharsets.UTF_8) : "";
        } catch (Throwable t) { return null; }
    }

    /** The whole file (at most max bytes; a longer file is an error). */
    static String readFile(File f, int max) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                b.write(buf, 0, n);
                if (b.size() > max) throw new IOException(f.getName() + " is larger than expected");
            }
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    static String lineValue(String text, String key) {
        for (String line : text.split("\n")) {
            line = line.trim();
            if (line.startsWith(key + "=")) return line.substring(key.length() + 1).trim();
        }
        return "";
    }

    static int parseInt(String s) { try { return Integer.parseInt(s.trim()); } catch (Throwable t) { return 0; } }
}
