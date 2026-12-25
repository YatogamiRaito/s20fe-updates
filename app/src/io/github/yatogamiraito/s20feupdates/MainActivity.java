/*
 * S20 FE updates.
 *
 * Reads a signed list (updates.json + updates.json.sig, ECDSA P-256; see UpdateList) and offers two things:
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
 * The same way through the recovery does two more things: changing the recovery (a zip from the list with
 * recovery/recovery-binary, which writes only the recovery partition) and returning to the kernel the last kernel update
 * replaced (a small zip the app makes itself from recovery/restore-binary; nothing is downloaded). A new ROM release is
 * only shown, with its page. CheckJob looks at the list once a day and notifies.
 *
 * It also switches the ROM's thermal profile when the ROM supports it (ro.raito.thermal_profiles=1): the choice is
 * Settings.Global raito_thermal_profile ("cool" or "aggressive"), which the ROM's SDHMS reads when it starts, so the
 * phone restarts after a change. Writing it needs WRITE_SECURE_SETTINGS, granted by the ROM's privapp list.
 *
 * And it makes problem reports the user can send: see Reports and ReportService.
 */
package io.github.yatogamiraito.s20feupdates;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Insets;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.Switch;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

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
    static final String ACTION_CHECK = "io.github.yatogamiraito.s20feupdates.CHECK";
    // the kernel the last kernel update replaced, kept by the recovery script
    static final File KERNEL_BACKUP = new File("/cache/kupdate/boot.bak");
    // which recovery was installed from here last ("release="), written by the recovery script
    static final File RECOVERY_NOTE = new File(DIR, "last_kupdate-recovery");

    /** Writes the AOSP block map of zipFd (on the unencrypted /cache) to mapFd; ranges or a negative error. */
    static native int makeBlockMap(int zipFd, long size, int mapFd);

    static final String URL_PROJECT = "https://github.com/YatogamiRaito/s20fe-oneui9";
    static final String URL_KERNEL = "https://github.com/YatogamiRaito/s20fe-kernel";
    static final String URL_ISSUES = "https://github.com/YatogamiRaito/s20fe-oneui9/issues";
    static final String URL_TELEGRAM = "https://t.me/raitoproject";

    SharedPreferences prefs;
    volatile JSONObject chosen;
    volatile JSONObject appUpdate;
    volatile UpdateList found;
    volatile boolean busy;
    volatile boolean errorShown;
    BroadcastReceiver appReceiver;

    // thermal profile (see the header)
    static final String PROFILE_KEY = "raito_thermal_profile";
    static final String PROFILE_COOL = "cool", PROFILE_AGGRESSIVE = "aggressive";
    // the test channel button is hidden unless the test channel is on or the logo is long-pressed
    boolean channelRevealed;

    // pages, in the order of the bar at the bottom; About is opened from the header
    static final int UPDATES = 0, REPORT = 1, PHONE = 2, ABOUT = 3;
    Ui ui;
    final Ui.Page[] pages = new Ui.Page[4];
    final LinearLayout[] tabs = new LinearLayout[3];
    int page = -1, before = UPDATES;         // the page shown, and the one About returns to
    OnBackInvokedCallback back;

    TextView channelValue, infoText, progressText, log, profileNote;
    ProgressBar progress;
    Button checkBtn, installBtn, appBtn, channelBtn, detailsBtn, restoreBtn;
    Switch daily;
    RadioButton coolBtn, aggressiveBtn;
    LinearLayout infoCard, checkCard, romCard, recoveryCard;
    Health health;
    Reports reports;
    static final String ACTION_SEND_REPORT = "io.github.yatogamiraito.s20feupdates.SEND_REPORT";
    static volatile boolean nativeLoaded;

    void link(LinearLayout group, int res, final String url) {
        ui.line(group);
        TextView t = ui.text(getString(res), 16f, R.color.accent, true);
        t.setPadding(0, ui.dp(4), 0, ui.dp(4));
        t.setOnClickListener(v -> browse(url));
        group.addView(t, Ui.lp(0));
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setTitle(getString(R.string.app_name));
        prefs = getSharedPreferences("s20fe", 0);
        ui = new Ui(this);
        pages[UPDATES] = updatesPage();
        reports = new Reports(this);
        pages[REPORT] = reports.build();
        health = new Health(this);
        pages[PHONE] = health.build();
        // Thermal profile, only on ROMs that read the setting
        if ("1".equals(prop("ro.raito.thermal_profiles", ""))) pages[PHONE].add(profileCard());
        LinearLayout dev = ui.group();
        ui.row(dev, R.string.lbl_model, model());
        ui.row(dev, R.string.lbl_firmware, prop("ro.boot.bootloader", "?"));
        pages[PHONE].add(dev);
        pages[ABOUT] = aboutPage();

        FrameLayout stack = new FrameLayout(this);
        for (int i = 0; i < pages.length; i++) {
            pages[i].setVisibility(View.GONE);
            pages[i].about.setOnClickListener(v -> open(page == ABOUT ? before : ABOUT));
            pages[i].logo.setOnLongClickListener(v -> { channelRevealed = true; showChannel(); open(UPDATES); return true; });
            stack.addView(pages[i]);
        }
        LinearLayout bar = new LinearLayout(this);
        int[][] t = {{R.drawable.ic_updates, R.string.card_updates}, {R.drawable.ic_report, R.string.tab_report}, {R.drawable.ic_phone, R.string.tab_phone}};
        for (int i = 0; i < 3; i++) bar.addView(tabs[i] = tab(i, t[i][0], t[i][1]), new LinearLayout.LayoutParams(0, Ui.WRAP, 1f));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(getColor(R.color.bg));
        root.addView(stack, new LinearLayout.LayoutParams(Ui.FILL, 0, 1f));
        root.addView(bar, Ui.lp(0));
        root.setOnApplyWindowInsetsListener((v, w) -> {
            Insets in = w.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            for (Ui.Page p : pages) p.insets(in.left, in.top, in.right);
            bar.setPadding(in.left + ui.dp(8), ui.dp(6), in.right + ui.dp(8), in.bottom + ui.dp(6));
            return WindowInsets.CONSUMED;
        });
        setContentView(root);

        boolean send = b == null && ACTION_SEND_REPORT.equals(getIntent().getAction());
        open(b != null ? b.getInt("page", UPDATES) : send || ReportService.phase != ReportService.IDLE || ReportService.unfinished(this) ? REPORT : UPDATES);
        say("App: " + ownVersionName() + " (" + ownVersionCode() + ")");
        if (send) reports.send();
        if (b == null && ACTION_CHECK.equals(getIntent().getAction())) { open(UPDATES); startCheck(); }
        CheckJob.plan(this);
        // asked once; the switch asks again when it is turned on
        if (b == null && !send && CheckJob.wanted(this) && !prefs.getBoolean("asked_notify", false)) askToNotify();
    }

    /** Without this permission the daily check has no way to say anything. */
    void askToNotify() {
        prefs.edit().putBoolean("asked_notify", true).apply();
        if (checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[] {"android.permission.POST_NOTIFICATIONS"}, 2);
    }

    @Override
    protected void onSaveInstanceState(Bundle b) { super.onSaveInstanceState(b); b.putInt("page", page); }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if (ACTION_SEND_REPORT.equals(i.getAction())) { open(REPORT); reports.send(); }
        else if (ACTION_CHECK.equals(i.getAction())) { open(UPDATES); if (!busy) startCheck(); }
        else if (ReportService.phase != ReportService.IDLE) open(REPORT);
    }

    @Override
    protected void onResume() { super.onResume(); reports.onResume(); }

    @Override
    protected void onPause() { super.onPause(); reports.onPause(); }

    // ---------------------------------------------------------------- pages

    private LinearLayout tab(int i, int icon, int label) {
        LinearLayout t = new LinearLayout(this);
        t.setOrientation(LinearLayout.VERTICAL);
        t.setGravity(Gravity.CENTER_HORIZONTAL);
        t.setMinimumHeight(ui.dp(56));
        t.setPadding(0, ui.dp(5), 0, ui.dp(5));
        ImageView v = new ImageView(this);
        v.setImageResource(icon);
        v.setScaleType(ImageView.ScaleType.CENTER);
        t.addView(v, new LinearLayout.LayoutParams(ui.dp(60), ui.dp(30)));
        TextView n = ui.text(getString(label), 12f, R.color.text_secondary, false);
        n.setSingleLine(true);
        n.setEllipsize(TextUtils.TruncateAt.END);
        n.setPadding(0, ui.dp(2), 0, 0);
        t.addView(n, new LinearLayout.LayoutParams(Ui.WRAP, Ui.WRAP));
        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(ui.dp(20));
        mask.setColor(0xFFFFFFFF);
        t.setBackground(new RippleDrawable(ColorStateList.valueOf(getColor(R.color.line)), null, mask));
        t.setOnClickListener(x -> open(i));
        return t;
    }

    void open(int p) {
        if (p == page) return;
        if (p == ABOUT) {
            before = page < 0 ? UPDATES : page;
            back = () -> open(before);
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back);
        } else if (back != null) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(back);
            back = null;
        }
        page = p;
        for (int i = 0; i < pages.length; i++) Ui.show(pages[i], i == p);
        showTabs();
    }

    /** The page shown is marked; the report's icon turns red while a recording runs. */
    void showTabs() {
        if (tabs[0] == null) return;           // the pages are built before the bar
        for (int i = 0; i < tabs.length; i++) {
            boolean on = i == page, rec = i == REPORT && ReportService.phase == ReportService.RECORDING;
            ImageView v = (ImageView) tabs[i].getChildAt(0);
            TextView n = (TextView) tabs[i].getChildAt(1);
            v.setImageTintList(ColorStateList.valueOf(getColor(rec ? R.color.err : on ? R.color.accent : R.color.text_secondary)));
            GradientDrawable g = new GradientDrawable();
            g.setCornerRadius(ui.dp(15));
            g.setColor(on ? getColor(R.color.line) : 0);
            v.setBackground(g);
            n.setTextColor(getColor(on ? R.color.text_primary : R.color.text_secondary));
            n.setTypeface(on ? Ui.STRONG : Ui.REGULAR);
            tabs[i].setSelected(on);
        }
    }

    private Ui.Page aboutPage() {
        Ui.Page p = ui.new Page(R.string.app_name, getString(R.string.about_version, ownVersionName(), (int) ownVersionCode()));
        LinearLayout c = ui.group();
        int[] lines = {R.string.about_dev, R.string.about_rom, R.string.about_thanks, R.string.about_license};
        for (int i = 0; i < lines.length; i++) c.addView(ui.text(getString(lines[i]), 15f, i < 2 ? R.color.text_primary : R.color.text_secondary, false), Ui.lp(i == 0 ? 0 : ui.dp(6)));
        link(c, R.string.link_project, URL_PROJECT);
        link(c, R.string.link_kernel, URL_KERNEL);
        link(c, R.string.link_issues, URL_ISSUES);
        link(c, R.string.link_telegram, URL_TELEGRAM);
        p.add(c);
        checkCard = ui.group();
        checkCard.setVisibility(View.GONE);
        Button check = ui.button(R.string.btn_syscheck, Ui.PLAIN, v -> showSystemCheck());
        p.add(check);
        p.add(checkCard);
        return p;
    }

    private Ui.Page updatesPage() {
        Ui.Page p = ui.new Page(R.string.card_updates, getString(R.string.status_idle));
        progress = p.progress;
        progressText = ui.text("", 14f, R.color.on_hero, false);
        progressText.setVisibility(View.GONE);
        p.hero.addView(progressText, p.hero.indexOfChild(progress) + 1, Ui.lp(ui.dp(4)));
        installBtn = ui.button(R.string.btn_install, Ui.HERO, v -> {
            if (busy || chosen == null) return;
            if (Ui.confirmed(installBtn, downloadQuestion(chosen, getString(R.string.btn_install_confirm)))) startInstall(chosen);
        });
        installBtn.setVisibility(View.GONE);
        ui.add(p.hero, installBtn);
        appBtn = ui.button(R.string.btn_update_app, Ui.HERO, v -> { if (!busy && appUpdate != null) startAppInstall(); });
        appBtn.setVisibility(View.GONE);
        ui.add(p.hero, appBtn);
        checkBtn = ui.button(R.string.btn_check, Ui.HERO, v -> startCheck());
        ui.add(p.hero, checkBtn);

        // what the check found: versions and release notes
        infoCard = ui.group();
        infoText = ui.text("", 15f, R.color.text_primary, false);
        infoText.setLineSpacing(0, 1.12f);
        infoText.setTextIsSelectable(true);
        infoCard.addView(infoText);
        infoCard.setVisibility(View.GONE);
        p.add(infoCard);
        romCard = ui.group();
        romCard.setVisibility(View.GONE);
        p.add(romCard);

        LinearLayout c = ui.group();
        ui.row(c, R.string.lbl_kernel, kernelRelease());
        ui.row(c, R.string.lbl_rom, prop("ro.unica.version", "?") + " (ABI " + prop("ro.s20fe.rom_abi", "-") + ")");
        ui.row(c, R.string.lbl_app, ownVersionName() + " (" + ownVersionCode() + ")");
        channelValue = ui.row(c, R.string.lbl_channel, "");
        channelBtn = ui.button(R.string.btn_to_test, Ui.PLAIN, v -> {
            if (busy) return;
            // going to the test channel takes a second tap: its updates are not tested yet
            if (!testChannel() && !Ui.confirmed(channelBtn, R.string.btn_to_test_confirm)) return;
            prefs.edit().putBoolean("test", !testChannel()).apply();
            showChannel();
            chosen = null;
            appUpdate = null;
            found = null;
            ui(false, false);
            showFound();
            setInfo("");
            pages[UPDATES].title.setText(R.string.card_updates);
            pages[UPDATES].sub(getString(R.string.status_idle));
        });
        ui.add(c, channelBtn);
        showChannel();
        ui.line(c);
        daily = new Switch(this);
        daily.setText(R.string.daily_title);
        daily.setTextSize(16f);
        daily.setTypeface(Ui.REGULAR);
        daily.setTextColor(getColor(R.color.text_primary));
        daily.setMinHeight(ui.dp(48));
        daily.setChecked(CheckJob.wanted(this));
        daily.setOnCheckedChangeListener((v, on) -> {
            prefs.edit().putBoolean("daily", on).apply();
            CheckJob.plan(this);
            if (on) askToNotify();
        });
        c.addView(daily, Ui.lp(0));
        c.addView(ui.text(getString(R.string.daily_note), 13f, R.color.text_secondary, false), Ui.lp(0));
        p.add(c);

        // Last install result
        LinearLayout results = resultCard();
        restoreBtn = ui.button(R.string.btn_restore, Ui.PLAIN, v -> { if (!busy && Ui.confirmed(restoreBtn, R.string.btn_restore_confirm)) startInstall(null); });
        if (KERNEL_BACKUP.exists() || kernelWasReplaced()) ui.add(results, restoreBtn);
        p.add(results);
        recoveryCard = ui.group();
        recoveryCard.setVisibility(View.GONE);
        p.add(recoveryCard);

        detailsBtn = ui.button(R.string.details_show, Ui.PLAIN, v -> {
            boolean show = !log.isShown();
            Ui.show(log, show);
            detailsBtn.setText(show ? R.string.details_hide : R.string.details_show);
        });
        p.add(detailsBtn);
        log = p.note("");
        log.setTextIsSelectable(true);
        log.setVisibility(View.GONE);
        return p;
    }

    /** The last result says that a kernel was installed from here (for a ROM that does not let the app look at the backup). */
    static boolean kernelWasReplaced() {
        String s = readSmall(new File(RESULT_FILES[0]));
        return s != null && (s.contains("Kernel installed") || s.contains("Kernel restored"));
    }

    boolean onMobileData() {
        try { return getSystemService(ConnectivityManager.class).isActiveNetworkMetered(); } catch (Throwable t) { return false; }
    }

    /** What the second tap will do; on mobile data it says first how much will be downloaded. */
    String downloadQuestion(JSONObject o, String question) {
        return onMobileData() ? getString(R.string.metered, (int) ((o.optLong("size") + (1 << 20) - 1) >> 20)) + " " + question : question;
    }

    /** The ROM and the recoveries the check found. */
    void showFound() {
        UpdateList u = found;
        romCard.removeAllViews();
        recoveryCard.removeAllViews();
        Ui.show(romCard, u != null && u.rom != null);
        Ui.show(recoveryCard, u != null && !u.recoveries.isEmpty());
        if (u == null) return;
        if (u.rom != null) {
            final String url = u.rom.optString("url");
            ui.title(romCard, R.string.card_rom);
            romCard.addView(ui.text(getString(R.string.info_installed, prop("ro.unica.version", "?")) + "\n" + getString(R.string.info_available, u.rom.optString("version")), 15f, R.color.text_primary, false), Ui.lp(ui.dp(6)));
            String notes = u.rom.optString("notes", "");
            if (!notes.isEmpty()) romCard.addView(ui.text(notes, 15f, R.color.text_primary, false), Ui.lp(ui.dp(8)));
            romCard.addView(ui.text(getString(R.string.rom_how), 13f, R.color.text_secondary, false), Ui.lp(ui.dp(8)));
            ui.add(romCard, ui.button(R.string.btn_rom_page, Ui.PLAIN, v -> browse(url)));
        }
        if (u.recoveries.isEmpty()) return;
        ui.title(recoveryCard, R.string.card_recovery);
        TextView why = ui.text(getString(R.string.recovery_explain), 13f, R.color.text_secondary, false);
        why.setLineSpacing(0, 1.12f);
        recoveryCard.addView(why, Ui.lp(ui.dp(4)));
        String note = readSmall(RECOVERY_NOTE), last = note == null ? "" : lineValue(note, "release");
        if (!last.isEmpty()) recoveryCard.addView(ui.text(getString(R.string.recovery_last, last), 14f, R.color.text_primary, false), Ui.lp(ui.dp(8)));
        for (final JSONObject r : u.recoveries) {
            final String name = r.optString("release");
            final Button[] b = new Button[1];
            b[0] = ui.button(R.string.card_recovery, Ui.PLAIN, v -> {
                if (!busy && Ui.confirmed(b[0], downloadQuestion(r, getString(R.string.btn_recovery_confirm, name)))) startInstall(asPackage(r));
            });
            b[0].setText(getString(R.string.btn_recovery, name));
            ui.add(recoveryCard, b[0]);
        }
    }

    /** A recovery's entry in the form install() takes: the recovery script compares "release" with the zip's own. */
    static JSONObject asPackage(JSONObject r) {
        try { return new JSONObject(r.toString()).put("kernel_release", r.getString("release")); }
        catch (org.json.JSONException e) { throw new IllegalStateException(e); }
    }

    void browse(String url) {
        try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); } catch (Throwable e) { Log.i(TAG, "no browser: " + e); }
    }

    /** The recovery's results, one coloured line per message. */
    LinearLayout resultCard() {
        LinearLayout card = ui.group();
        ui.title(card, R.string.card_result);
        String mine = prefs.getString("install_id", "");
        boolean any = false;
        for (String f : RESULT_FILES) {
            String s = readSmall(new File(f));
            if (s == null || s.trim().isEmpty()) continue;
            any = true;
            String id = lineValue(s, "install_id");
            if (!id.isEmpty()) card.addView(ui.text(getString(id.equals(mine) ? R.string.result_mine : R.string.result_older), 13f, R.color.text_secondary, false), Ui.lp(ui.dp(4)));
            for (String line : s.trim().split("\n")) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("****") || line.startsWith("install_id=")) continue;
                int color = R.color.text_primary;
                String low = line.toLowerCase();
                String mark = "";
                if (low.startsWith("error") || line.startsWith("!!!") || low.contains("restore failed")) { color = R.color.err; mark = "✗ "; }
                else if (low.contains("kernel installed") || low.contains("recovery installed") || low.contains("kernel restored") || low.contains("installed by recovery") || low.contains("matches the app")) { color = R.color.ok; mark = "✓ "; }
                else if (low.startsWith("nothing was written") || low.startsWith("no expectation") || low.contains("already installed") || low.startsWith("note")) { color = R.color.warn; mark = "! "; }
                TextView t = ui.text(mark + line, 14f, color, false);
                t.setTextIsSelectable(true);
                card.addView(t, Ui.lp(ui.dp(4)));
            }
        }
        if (!any) card.addView(ui.text(getString(R.string.result_none), 15f, R.color.text_secondary, false), Ui.lp(ui.dp(4)));
        return card;
    }

    boolean testChannel() { return prefs.getBoolean("test", false); }

    void showChannel() {
        channelValue.setText(testChannel() ? R.string.channel_test : R.string.channel_stable);
        channelValue.setTextColor(getColor(testChannel() ? R.color.warn : R.color.text_primary));
        Ui.disarm(channelBtn);
        channelBtn.setText(testChannel() ? R.string.btn_to_stable : R.string.btn_to_test);
        // someone on the test channel must always be able to go back
        Ui.show(channelBtn, testChannel() || channelRevealed);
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
        LinearLayout c = ui.group();
        ui.title(c, R.string.card_profile);
        TextView why = ui.text(getString(R.string.profile_explain), 13f, R.color.text_secondary, false);
        why.setLineSpacing(0, 1.12f);
        c.addView(why, Ui.lp(ui.dp(4)));
        coolBtn = profileOption(c, R.string.profile_cool, PROFILE_COOL);
        aggressiveBtn = profileOption(c, R.string.profile_aggressive, PROFILE_AGGRESSIVE);
        profileNote = ui.text("", 14f, R.color.warn, false);
        c.addView(profileNote, Ui.lp(ui.dp(4)));
        if (checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") != 0) {
            coolBtn.setEnabled(false);
            aggressiveBtn.setEnabled(false);
        }
        showProfile();
        return c;
    }

    private RadioButton profileOption(LinearLayout c, int name, String value) {
        RadioButton r = new RadioButton(this);
        r.setText(name);
        r.setTextSize(16f);
        r.setTypeface(Ui.REGULAR);
        r.setTextColor(getColor(R.color.text_primary));
        r.setButtonTintList(ColorStateList.valueOf(getColor(R.color.accent)));
        r.setMinHeight(ui.dp(48));
        r.setOnClickListener(v -> {
            boolean same = value.equals(profileSelected());
            // the mark stays on the saved profile until the second tap has saved the other one
            if (same || busy) { Ui.disarm(coolBtn); Ui.disarm(aggressiveBtn); showProfile(); return; }
            boolean go = Ui.confirmed(r, R.string.btn_profile_confirm);
            coolBtn.setChecked(PROFILE_COOL.equals(profileSelected()));
            aggressiveBtn.setChecked(PROFILE_AGGRESSIVE.equals(profileSelected()));
            if (go) switchProfile();
        });
        c.addView(r, Ui.lp(ui.dp(4)));
        return r;
    }

    void showProfile() {
        String sel = profileSelected();
        boolean aggressive = PROFILE_AGGRESSIVE.equals(sel);
        coolBtn.setChecked(!aggressive);
        aggressiveBtn.setChecked(aggressive);
        if (!coolBtn.isEnabled()) profileNote(getString(R.string.profile_no_permission), R.color.warn);
        else profileNote(sel.equals(profileActive()) ? "" : getString(R.string.profile_pending, getString(aggressive ? R.string.profile_aggressive : R.string.profile_cool)), R.color.warn);
    }

    private void profileNote(String s, int color) {
        profileNote.setText(s);
        profileNote.setTextColor(getColor(color));
        Ui.show(profileNote, !s.isEmpty());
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
        if (!ok) { showProfile(); profileNote(getString(R.string.err_profile), R.color.err); return; }
        showProfile();
        if (next.equals(profileActive())) { say("Thermal profile set back to " + next + ", the one running now: no restart needed."); return; }
        say("Thermal profile set to " + next + "; restarting.");
        try {
            getSystemService(PowerManager.class).reboot(null);
        } catch (Throwable t) {
            Log.i(TAG, "reboot failed: " + t + (t.getCause() != null ? " / " + t.getCause() : ""));
        }
        profileNote(getString(R.string.status_profile_restart), R.color.warn);
    }

    /** Technical log (the "details" text) and, for errors, a clear one-sentence message on the Updates page. */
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
        setStatus(getString(r));
    }

    /** The Updates page's headline. */
    void setStatus(final String msg) {
        runOnUiThread(() -> { pages[UPDATES].title.setText(msg); pages[UPDATES].sub(""); });
    }

    void setInfo(final String msg) {
        runOnUiThread(() -> { infoText.setText(msg); Ui.show(infoCard, !msg.isEmpty()); });
    }

    /** A stage with an indeterminate bar. */
    void stage(final int res) {
        setStatus(getString(res));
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
                Ui.show(installBtn, canInstall);
                restoreBtn.setEnabled(!busyNow);
                for (int i = 0; i < recoveryCard.getChildCount(); i++) if (recoveryCard.getChildAt(i) instanceof Button) recoveryCard.getChildAt(i).setEnabled(!busyNow);
                appBtn.setEnabled(!busyNow && appUpdate != null);
                Ui.show(appBtn, appUpdate != null);
                // one main button: installing what was found comes before checking again
                ui.style(appBtn, canInstall ? Ui.GLASS : Ui.HERO);
                ui.style(checkBtn, canInstall || appUpdate != null ? Ui.GLASS : Ui.HERO);
                if (!busyNow) { progress.setVisibility(View.GONE); progressText.setVisibility(View.GONE); }
                if (!canInstall) Ui.disarm(installBtn);
            }
        });
    }

    // ---------------------------------------------------------------- check

    void startCheck() {
        errorShown = false;
        ui(true, false);
        setInfo("");
        stage(R.string.stage_checking);
        new Thread(new Runnable() {
            public void run() {
                boolean ok = false;
                try { ok = check(); } catch (Throwable t) { Log.e(TAG, "failed", t); say("ERROR: " + t); }
                if (!errorShown) summarize();
                runOnUiThread(() -> showFound());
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
            setStatus(getString(R.string.status_kernel_available));
        } else if (a != null) {
            sb.append(getString(R.string.info_installed, ownVersionName())).append('\n');
            sb.append(getString(R.string.info_available, a.optString("version_name", "?")));
            String n = a.optString("notes", "");
            if (!n.isEmpty()) sb.append("\n\n").append(n);
            setStatus(getString(R.string.status_app_available));
        } else {
            setStatus(getString(found != null && found.rom != null ? R.string.status_rom_available : R.string.status_uptodate));
        }
        setInfo(sb.toString());
    }

    boolean check() throws Exception {
        chosen = null;
        appUpdate = null;
        found = null;
        UpdateList u = UpdateList.fetch(prefs, ownVersionCode(), ownVersionName(), this::say);
        if (u == null) return false;
        found = u;
        appUpdate = u.app;
        chosen = u.kernel;
        return chosen != null;
    }

    // ---------------------------------------------------------------- install through the recovery

    /** Installs the package k names (a kernel or a recovery); null returns to the previous kernel. */
    void startInstall(final JSONObject k) {
        errorShown = false;
        ui(true, false);
        new Thread(new Runnable() {
            public void run() {
                boolean armed = false;
                try { armed = install(k); } catch (Throwable t) { Log.e(TAG, "failed", t); say("ERROR: " + t); }
                // Once the recovery command is stored the next restart installs the update, which
                // reads the zip through the block map: keep all of it until then.
                // An interrupted download (PART) stays too: the next try goes on from there.
                if (!armed) { ZIP.delete(); MAP.delete(); MAP_CHECK.delete(); EXPECT.delete(); }
                ui(false, !armed && chosen != null);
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
        boolean restore = k == null;
        long size = restore ? 0 : k.getLong("size");
        String wantSha = restore ? "" : k.getString("sha256").toLowerCase();
        String release = restore ? "previous" : k.getString("kernel_release");
        // the beginning of this very package may be there from an interrupted download
        boolean resume = !restore && wantSha.equals(prefs.getString("part_sha", ""));
        if (!resume) mustDelete(PART);
        // the recovery script keeps a copy of what it replaces next to the package
        if (DIR.getUsableSpace() + PART.length() < size + (100L << 20)) { say("ERROR: not enough free space in /cache."); return false; }

        // Everything an earlier install may have left must be gone before the new package exists: a block
        // map of an older package would make the recovery install that one. Failing to remove any of them
        // stops the install here, before anything is downloaded.
        mustDelete(EXPECT);
        mustDelete(MAP);
        mustDelete(MAP_CHECK);
        mustDelete(ZIP);
        mustDelete(UNCRYPT_FILE);
        // the last_* results survive every boot; an install refused before its script runs would
        // otherwise show the previous run's result as its own (the install id below also tells them apart)
        for (String f : RESULT_FILES) {
            File rf = new File(f);
            if (rf.exists() && !rf.delete() && rf.exists()) say("Note: cannot remove the old result " + rf.getName() + "; results carry an install id.");
        }

        if (restore) {
            stage(R.string.stage_preparing);
            makeRestoreZip(PART);
            size = PART.length();
            wantSha = Net.sha256(PART);
        } else {
            prefs.edit().putString("part_sha", wantSha).commit();
            say("Downloading " + k.getString("url"));
            stage(R.string.stage_downloading);
            final long[] step = {PART.length()};
            Net.download(k.getString("url"), PART, size, (got, all) -> {
                progress(got, all);
                if (got - step[0] >= (8L << 20)) { step[0] = got; say("  " + (got >> 20) + " / " + (all >> 20) + " MB"); }
            }, this::say);
            stage(R.string.stage_verifying);
            String sha = Net.sha256(PART);
            if (PART.length() != size || !sha.equals(wantSha)) {
                say("ERROR: download is damaged (size " + PART.length() + ", sha256 " + sha + "). Try again.");
                mustDelete(PART);
                return false;
            }
        }
        prefs.edit().remove("part_sha").commit();
        if (!PART.renameTo(ZIP)) throw new IOException("cannot rename the download");
        ZIP.setReadable(true, false);
        if (ZIP.length() != size) throw new IOException("the package on /cache has " + ZIP.length() + " bytes, expected " + size);
        say("Package ready (sha256 " + wantSha.substring(0, 16) + "...).");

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
        setStatus(getString(R.string.status_manual_restart));
        return true;
    }

    /** The package that returns to the previous kernel: only the script, which the APK carries as an asset. */
    void makeRestoreZip(File out) throws IOException {
        try (InputStream in = getAssets().open("restore-binary"); FileOutputStream f = new FileOutputStream(out); ZipOutputStream z = new ZipOutputStream(f)) {
            z.putNextEntry(new ZipEntry("META-INF/com/google/android/update-binary"));
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) z.write(buf, 0, n);
            z.closeEntry();
            z.putNextEntry(new ZipEntry("META-INF/com/google/android/updater-script"));
            z.write("#dummy\n".getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
            z.finish();
            f.getFD().sync();
        }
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
        ui.title(checkCard, R.string.card_syscheck);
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
        checkCard.addView(ui.text(getString(R.string.chk_summary, ok, all) + "  (Android SDK " + Build.VERSION.SDK_INT
                + ", target " + getApplicationInfo().targetSdkVersion + ")", 13f, R.color.text_secondary, false), Ui.lp(ui.dp(8)));
        checkCard.setVisibility(View.VISIBLE);
        say("System check: " + ok + "/" + all);
    }

    void checkRow(String what, boolean good, String why) {
        TextView t = ui.text((good ? "\u2713 " : "\u2717 ") + what + (good ? "" : ": " + getString(R.string.chk_missing)
                + (why != null ? " (" + why + ")" : "")), 14f, good ? R.color.ok : R.color.err, false);
        t.setTextIsSelectable(true);
        checkCard.addView(t, Ui.lp(ui.dp(4)));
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
            HttpURLConnection c = Net.open(a.getString("url"), 0);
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
                if (st == PackageInstaller.STATUS_SUCCESS) { say("The app was updated. Open it again to use the new version."); setStatus(getString(R.string.status_uptodate)); }
                else say("The app was not updated (status " + st + (msg != null ? ": " + msg : "") + ").");
                unregisterReceiver(this);
                appReceiver = null;
                ui(false, chosen != null);
            }
        };
        registerReceiver(appReceiver, new IntentFilter(APP_RESULT_ACTION), Context.RECEIVER_NOT_EXPORTED);
    }

    // ---------------------------------------------------------------- helpers

    long ownVersionCode() { return versionCode(this); }

    String ownVersionName() { return versionName(this); }

    static long versionCode(Context c) {
        try { return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).getLongVersionCode(); }
        catch (Throwable t) { return 0; }
    }

    static String versionName(Context c) {
        try { return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName; }
        catch (Throwable t) { return "?"; }
    }

    /**
     * The phone's model. The ROM ships one vendor (the SM-G780G's) for all supported models, so
     * ro.product.vendor.model says SM-G780G on a 5G model too. The bootloader version names the real model
     * (G780GXX..., G781BXX..., G7810ZC..., G781NKS...); the bootloader's em.model comes next, the vendor's model last.
     */
    static String model() {
        String bl = prop("ro.boot.bootloader", "");
        if (bl.startsWith("G780G")) return "SM-G780G";
        if (bl.startsWith("G781B")) return "SM-G781B";
        if (bl.startsWith("G7810")) return "SM-G7810";
        if (bl.startsWith("G781N")) return "SM-G781N";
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
