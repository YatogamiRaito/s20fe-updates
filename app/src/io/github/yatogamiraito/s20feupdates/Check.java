/*
 * One look at what there is for this phone, which the Updates page and the daily check (CheckJob) both take, so that they
 * can never disagree. The list of releases (releases.json) goes first. updates.json is for what that does not have: a
 * phone with a ROM it does not name, and the other recoveries.
 *
 * Copyright (C) 2026 YatogamiRaito. GPL-2.0-or-later.
 */
package io.github.yatogamiraito.s20feupdates;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class Check {
    /** What the recovery script keeps beside the packages, and room for the logs. */
    static final long CACHE_KEPT = 100L << 20;
    /** Which release the recovery is, said by itself as it starts; see Way.recovery. */
    static final File RECOVERY_SAID = new File(MainActivity.DIR, "last_skyward");
    private static final String RECOVERY_PARTITION = "/dev/block/by-name/recovery";

    /** Null when there is no list of releases, or it does not know the installed ROM. */
    Way way;
    Recovery recovery;
    /** Null when it could not be read and the list of releases was enough. */
    UpdateList old;
    /** The next thing to install through the recovery, first of `restarts`; empty when there is none. */
    List<Package> restarts = new ArrayList<>();
    Package app;
    /** The newest ROM, where it only comes whole; and its page. */
    String wholeRom, wholeNotes = "", wholePage = MainActivity.URL_DOWNLOAD;

    private Check() {}

    /**
     * The recovery the phone has. Its partition is only read where the user started this, or root was given before: some
     * root managers ask, and the daily check is not to raise questions. What was seen stays for the page to show.
     */
    static Recovery recovery(SharedPreferences prefs, boolean asked, UpdateList.Log log) {
        if (asked || prefs.getBoolean("recovery_read", false)) {
            Process p = null;
            try {
                p = new ProcessBuilder("su", "-c", "cat " + RECOVERY_PARTITION).redirectError(new File("/dev/null")).start();
                p.getOutputStream().close();
                Recovery r = Recovery.read(p.getInputStream());
                prefs.edit().putBoolean("recovery_read", true).putString("recovery_kind", r.kind.name()).putString("recovery_version", r.version).apply();
                return r;
            } catch (IOException | RuntimeException e) {
                log.say("The recovery partition cannot be read: " + e.getMessage());
            } finally {
                if (p != null) p.destroy();
            }
            prefs.edit().remove("recovery_read").remove("recovery_kind").remove("recovery_version").apply();
        }
        return told();
    }

    /** What the last look at it saw, for the page to open with. */
    static Recovery lastSeen(SharedPreferences prefs) {
        try { return new Recovery(Recovery.Kind.valueOf(prefs.getString("recovery_kind", "")), prefs.getString("recovery_version", ""), true); }
        catch (IllegalArgumentException e) { return told(); }
    }

    private static Recovery told() {
        String note = MainActivity.readSmall(MainActivity.RECOVERY_NOTE);
        return Recovery.told(Way.recovery(note == null ? null : MainActivity.lineValue(note, "release"), MainActivity.readSmall(RECOVERY_SAID)));
    }

    /** Null when what was read cannot be trusted (an ERROR line says why); throws when nothing could be read. */
    static Check run(Context c, SharedPreferences prefs, boolean asked, UpdateList.Log log) throws Exception {
        Check k = new Check();
        long code = MainActivity.versionCode(c);
        k.recovery = recovery(prefs, asked, log);
        Map<String, Object> list;
        try {
            list = releases(prefs, log);
        } catch (Releases.Refused e) {
            log.say("ERROR: the signed list of releases is not gone by (" + e.getMessage() + "). Nothing will be installed.");
            return null;
        }
        Way w = list == null ? null : Way.of(list, phone(prefs, code, k.recovery, log), Locale.getDefault().getLanguage());
        if (w != null) {
            if (w.problem != null) log.say("The ROM cannot be updated in parts: " + w.problem);
            k.app = w.app;
            k.wholeRom = w.whole;
            if (w.installed != null) {
                k.way = w;
                if (w.app == null) k.restarts = w.restarts;
                log.say("ROM " + w.installed + (w.hasRom() ? ", to go through " + w.through : "") + "; to install: " + w.restarts);
            }
        }
        try {
            k.old = UpdateList.fetch(prefs, code, MainActivity.versionName(c), log);
        } catch (IOException e) {
            if (k.way == null) throw e;
            log.say("The list before that one cannot be read: " + e);
        }
        if (k.way != null) { k.clean(c); return k; }
        if (k.old == null) return null;
        if (k.app == null && k.old.app != null) k.app = k.old.appPackage();
        if (k.old.kernel != null) k.restarts.add(k.old.kernelPackage());
        if (k.wholeRom == null && k.old.rom != null) {
            k.wholeRom = k.old.rom.optString("version");
            k.wholeNotes = k.old.rom.optString("notes", "");
            k.wholePage = k.old.rom.optString("url");
        }
        k.clean(c);
        return k;
    }

    /** Where downloads wait, each named by its SHA-256, until the recovery or Android gets them. */
    static File downloads(Context c) { return new File(c.getFilesDir(), "updates"); }

    /** Removes every download but these, whole or begun. */
    static void keepOnly(Context c, Set<String> wanted) {
        File[] all = downloads(c).listFiles();
        if (all != null) for (File f : all) if (!wanted.contains(f.getName().replace(".part", ""))) f.delete();
    }

    /** With nothing left to install, nothing that was downloaded is of use. */
    private void clean(Context c) {
        if (app == null && restarts.isEmpty() && !MainActivity.working) keepOnly(c, new HashSet<>());
    }

    /** The newest list of releases any of its places has; null when none has one. */
    private static Map<String, Object> releases(SharedPreferences prefs, UpdateList.Log log) throws Exception {
        long seen = prefs.getLong("releases_serial", 0);
        Map<String, Object> best = null;
        Releases.Refused refused = null;
        for (String url : MainActivity.prop("ro.s20fe.releases_url", Config.RELEASES_URLS).split(" ")) {
            if (url.isEmpty()) continue;
            try {
                byte[] list = Net.get(url, (int) Releases.MAX_LIST);
                Map<String, Object> m = Releases.open(list, Net.get(url + ".p256", 256), Net.get(url + ".mldsa", MlDsa.SIGNATURE), Config.OTA_PUBKEY, Config.OTA_PUBKEY_ML_DSA, seen);
                log.say("List of releases " + m.get("serial") + " at " + url);
                if (best == null || (Long) m.get("serial") > (Long) best.get("serial")) best = m;
            } catch (IOException e) {
                log.say("No list of releases at " + url + ": " + e.getMessage());
            } catch (Releases.Refused e) {
                // Another place may have the good one: this may be the moment between two files being replaced.
                log.say("The list of releases at " + url + " is not gone by: " + e.getMessage());
                refused = e;
            }
        }
        if (best == null && refused != null) throw refused;
        if (best != null) prefs.edit().putLong("releases_serial", (Long) best.get("serial")).apply();
        return best;
    }

    private static Plan.Phone phone(SharedPreferences prefs, long appCode, Recovery recovery, UpdateList.Log log) {
        Plan.Phone p = new Plan.Phone();
        p.model = MainActivity.model().replace("SM-", "");
        p.channel = prefs.getBoolean("test", false) ? "test" : "stable";
        p.rom = MainActivity.prop("ro.unica.version", "");
        p.kernel = MainActivity.kernelRelease();
        p.app = String.valueOf(appCode);
        p.recovery = recovery.release();
        p.stock = recovery.kind == Recovery.Kind.STOCK;
        // What an earlier install left there goes before the next one comes.
        p.room = Math.max(0, MainActivity.DIR.getUsableSpace() + MainActivity.ZIP.length() + MainActivity.PART.length() - CACHE_KEPT);
        log.say("This phone: " + p.model + ", ROM " + p.rom + ", recovery " + recovery + (recovery.seen ? "" : " (not looked at)") + ", " + (p.room >> 20) + " MB for packages");
        return p;
    }

    static Package recoveryPackage(JSONObject r) {
        String release = r.optString("release");
        return Package.at("recovery", release, release, r.optString("notes", ""), r.optString("url"), r.optLong("size"), r.optString("sha256"));
    }
}
