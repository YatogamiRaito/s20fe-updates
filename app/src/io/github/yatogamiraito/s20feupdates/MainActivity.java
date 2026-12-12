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
 */
package io.github.yatogamiraito.s20feupdates;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.PendingIntent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import android.view.View;
import android.widget.Button;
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

    TextView status;
    Button checkBtn, installBtn, appBtn, channelBtn;
    SharedPreferences prefs;
    volatile JSONObject chosen;
    volatile JSONObject appUpdate;
    volatile boolean busy;
    boolean armed;
    BroadcastReceiver appReceiver;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setTitle("Kernel updates");
        prefs = getSharedPreferences("s20fe", 0);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(32, 32, 32, 32);
        checkBtn = new Button(this);
        checkBtn.setText("Check for updates");
        installBtn = new Button(this);
        installBtn.setText("Install");
        installBtn.setEnabled(false);
        appBtn = new Button(this);
        appBtn.setText("Update app");
        appBtn.setEnabled(false);
        channelBtn = new Button(this);
        status = new TextView(this);
        status.setTextSize(14f);
        status.setTextIsSelectable(true);
        status.setPadding(0, 24, 0, 0);
        root.addView(checkBtn);
        root.addView(installBtn);
        root.addView(appBtn);
        root.addView(channelBtn);
        root.addView(status);
        ScrollView sv = new ScrollView(this);
        sv.setFitsSystemWindows(true);
        sv.addView(root);
        setContentView(sv);
        showChannel();

        checkBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { startCheck(); }
        });
        channelBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (busy) return;
                prefs.edit().putBoolean("test", !testChannel()).apply();
                showChannel();
                chosen = null;
                appUpdate = null;
                installBtn.setEnabled(false);
                appBtn.setEnabled(false);
            }
        });
        installBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (busy || chosen == null) return;
                if (!armed) {
                    armed = true;
                    installBtn.setText("Tap again: download, reboot to recovery and install");
                    return;
                }
                startInstall();
            }
        });
        appBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (busy || appUpdate == null) return;
                startAppInstall();
            }
        });

        if (!busy) { PART.delete(); }
        say("App: " + ownVersionName() + " (" + ownVersionCode() + ")");
        say("ROM: " + prop("ro.unica.version", "?") + "  (kernel ABI " + prop("ro.s20fe.rom_abi", "none") + ")");
        say("Model: " + prop("ro.boot.bootloader", "?"));
        say("Kernel: " + kernelRelease());
        String mine = prefs.getString("install_id", "");
        for (String f : RESULT_FILES) {
            String s = readSmall(new File(f));
            if (s == null) continue;
            // a result written by an install this app did not start (or before the last one) must not be
            // taken for the last install's result
            String id = lineValue(s, "install_id");
            String note = id.isEmpty() ? "" : (id.equals(mine) ? ", from the last install started here" : ", from an OLDER install");
            say("\nLast recovery result (" + f + note + "):\n" + s.trim());
        }
        say("");
    }

    boolean testChannel() { return prefs.getBoolean("test", false); }

    void showChannel() {
        channelBtn.setText(testChannel() ? "Channel: test (tap for stable)" : "Channel: stable (tap for test)");
    }

    void say(final String s) {
        Log.i(TAG, s);
        runOnUiThread(new Runnable() { public void run() { status.append(s + "\n"); } });
    }

    void ui(final boolean busyNow, final boolean canInstall) {
        busy = busyNow;
        runOnUiThread(new Runnable() {
            public void run() {
                checkBtn.setEnabled(!busyNow);
                channelBtn.setEnabled(!busyNow);
                installBtn.setEnabled(!busyNow && canInstall);
                appBtn.setEnabled(!busyNow && appUpdate != null);
                if (!canInstall) { armed = false; installBtn.setText("Install"); }
            }
        });
    }

    // ---------------------------------------------------------------- check

    void startCheck() {
        ui(true, false);
        new Thread(new Runnable() {
            public void run() {
                boolean ok = false;
                try { ok = check(); } catch (Throwable t) { say("ERROR: " + t); }
                ui(false, ok);
            }
        }).start();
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
            JSONArray roms = k.optJSONArray("roms");
            if (roms != null && roms.length() > 0) {
                boolean hit = false;
                for (int j = 0; j < roms.length(); j++) if (roms.getString(j).equals(rom)) hit = true;
                if (!hit) continue;
            }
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
        ui(true, false);
        new Thread(new Runnable() {
            public void run() {
                boolean armed = false;
                try { armed = install(k); } catch (Throwable t) { say("ERROR: " + t); }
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
                if (got - step >= (8L << 20)) { step = got; say("  " + (got >> 20) + " / " + (size >> 20) + " MB"); }
            }
            ((FileOutputStream) out).getFD().sync();
        } finally { c.disconnect(); }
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
        say("Preparing the recovery block map...");
        int ranges;
        try {
            System.loadLibrary("kupdate_map");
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
        try {
            Object pm = getSystemService("power");
            pm.getClass().getMethod("reboot", String.class).invoke(pm, "recovery");
        } catch (Throwable t) {
            Log.i(TAG, "reboot failed: " + t + (t.getCause() != null ? " / " + t.getCause() : ""));
        }
        // reboot() returns only if it was refused (REBOOT is granted by the ROM's privapp list).
        say("The phone could not restart by itself. Restart it now (power menu > Restart):"
                + " it boots into recovery and installs the update.");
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

    // ---------------------------------------------------------------- app install

    void startAppInstall() {
        final JSONObject a = appUpdate;
        ui(true, false);
        new Thread(new Runnable() {
            public void run() {
                boolean committed = false;
                try { committed = installApp(a); } catch (Throwable t) { say("ERROR: " + t); }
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
                }
                s.fsync(out);
            } finally { c.disconnect(); }
            String sha = Util.hex(md.digest());
            if (got != size || !sha.equals(wantSha)) {
                say("ERROR: the app download is damaged (size " + got + ", sha256 " + sha + "). Nothing was installed.");
                return false;
            }
            say("Download verified (sha256 " + sha.substring(0, 16) + "...). Installing the app...");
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
                if (st == PackageInstaller.STATUS_SUCCESS) say("The app was updated. Open it again to use the new version.");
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
