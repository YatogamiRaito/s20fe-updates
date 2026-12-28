/*
 * The signed list (updates.json + updates.json.sig): downloads it, checks the signature and picks what is meant for this
 * phone and ROM. See Check for when it is used.
 *
 * Copyright (C) 2026 YatogamiRaito. GPL-2.0-or-later.
 */
package io.github.yatogamiraito.s20feupdates;

import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

final class UpdateList {
    interface Log { void say(String s); }

    static final long MAX_APP_SIZE = 64L << 20, MAX_RECOVERY_SIZE = 256L << 20;

    /** What the list has for this phone; null or empty when there is nothing (new). */
    JSONObject kernel, app, rom;
    final List<JSONObject> recoveries = new ArrayList<>();

    private final Log log;
    private final boolean test;
    private final int abi = parseInt(MainActivity.prop("ro.s20fe.rom_abi", "0"));
    private final String romVersion = MainActivity.prop("ro.unica.version", "");
    private final String bootloader = MainActivity.prop("ro.boot.bootloader", "");

    private UpdateList(Log log, boolean test) { this.log = log; this.test = test; }

    /** Null when the list cannot be trusted (an ERROR line says why); throws when it cannot be downloaded. */
    static UpdateList fetch(SharedPreferences prefs, long appCode, String appName, Log log) throws Exception {
        String url = MainActivity.prop("ro.s20fe.ota_url", MainActivity.DEFAULT_URL);
        log.say("Checking " + url);
        byte[] list = Net.get(url, 1 << 20);
        byte[] sig = Net.get(url + ".sig", 4096);
        if (!Util.verify(Config.OTA_PUBKEY, list, sig)) { log.say("ERROR: the update list signature is not valid. Nothing will be installed."); return null; }
        JSONObject m = new JSONObject(new String(list, StandardCharsets.UTF_8));
        if (m.optInt("format", 0) != 1) { log.say("ERROR: unknown list format; update this app."); return null; }
        long serial = m.getLong("serial");
        long seen = prefs.getLong("serial", 0);
        if (serial < seen) { log.say("ERROR: this list (" + serial + ") is older than one already seen (" + seen + ")."); return null; }
        prefs.edit().putLong("serial", serial).apply();

        UpdateList u = new UpdateList(log, prefs.getBoolean("test", false));
        u.pickApp(m.optJSONObject("app"), appCode, appName);
        u.pickRom(m.optJSONObject("rom"));
        u.pickRecoveries(m.optJSONArray("recoveries"));
        u.pickKernel(m.getJSONArray("kernels"));
        return u;
    }

    private boolean offered(JSONObject o) {
        String ch = o.optString("channel", "stable");
        return !o.optBoolean("withdrawn", false) && (ch.equals("stable") || (test && ch.equals("test")));
    }

    /** True when the entry's "models" names this phone. */
    private boolean forThisPhone(JSONObject o) {
        JSONArray a = o.optJSONArray("models");
        for (int i = 0; a != null && i < a.length(); i++) {
            String m = a.optString(i);
            if (m.length() == 5 && bootloader.startsWith(m)) return true;
        }
        return false;
    }

    Package appPackage() {
        return Package.at("app", app.optString("version_name"), app.optString("version_code"), app.optString("notes", ""), app.optString("url"), app.optLong("size"), app.optString("sha256"));
    }

    Package kernelPackage() {
        String release = kernel.optString("kernel_release");
        return Package.at("kernel", release, release, kernel.optString("notes", ""), kernel.optString("url"), kernel.optLong("size"), kernel.optString("sha256"));
    }

    private static boolean malformed(JSONObject o, long max) {
        long size = o.optLong("size", 0);
        return !Util.isSha256Hex(o.optString("sha256")) || !o.optString("url").startsWith("https://") || size <= 0 || size > max;
    }

    private void pickKernel(JSONArray ks) throws Exception {
        JSONObject best = null;
        for (int i = 0; i < ks.length(); i++) {
            JSONObject k = ks.getJSONObject(i);
            if (!offered(k)) continue;
            if (!bootloader.startsWith(k.optString("model_prefix", "G780G"))) continue;
            if (abi < k.optInt("rom_abi_min", 1) || abi > k.optInt("rom_abi_max", 1)) continue;
            // Only entries that name this ROM version: an entry without "roms" would match every ROM,
            // future ones too, and stay "available" until its kernel is installed (a probe never is).
            JSONArray roms = k.optJSONArray("roms");
            if (roms == null || roms.length() == 0) continue;
            boolean hit = false;
            for (int j = 0; j < roms.length(); j++) if (roms.getString(j).equals(romVersion)) hit = true;
            if (!hit) continue;
            if (best == null || k.getLong("seq") > best.getLong("seq")) best = k;
        }
        if (best == null) { log.say("No kernel update is published for this ROM (" + romVersion + ", ABI " + abi + ")."); return; }
        if (malformed(best, MAX_RECOVERY_SIZE)) {
            log.say("ERROR: the list entry for " + best.getString("name") + " is malformed; nothing will be installed.");
            return;
        }
        log.say("Newest for this ROM: " + best.getString("name") + "\n  " + best.getString("kernel_release"));
        if (best.getString("kernel_release").equals(MainActivity.kernelRelease())) { log.say("This kernel is already installed. You are up to date."); return; }
        log.say(String.format("Size: %.1f MB, channel: %s", best.getLong("size") / 1048576.0, best.optString("channel", "stable")));
        String notes = best.optString("notes", "");
        if (!notes.isEmpty()) log.say("\n" + notes + "\n");
        if (best.optBoolean("backup_advised", false))
            log.say("This update touches storage or encryption code: a backup is advised before installing.");
        log.say("Installing reboots the phone into recovery, writes the kernel and restarts. Your data is not touched.");
        kernel = best;
    }

    /** The list's "app" record, when it is newer than this app and made for this ROM. */
    private void pickApp(JSONObject a, long mine, String mineName) {
        if (a == null) return;
        try {
            if (!offered(a)) return;
            long vc = a.getLong("version_code");
            String name = a.optString("version_name", String.valueOf(vc));
            if (vc <= mine) { log.say("The app is up to date (" + mineName + ")."); return; }
            if (abi < a.optInt("min_rom_abi", 0)) {
                log.say("App " + name + " needs a newer ROM (kernel ABI " + a.optInt("min_rom_abi", 0) + "); this ROM has " + abi + ".");
                return;
            }
            if (malformed(a, MAX_APP_SIZE)) { log.say("ERROR: the list entry for the app update is malformed; ignoring it."); return; }
            log.say(String.format("App update available: %s (%d), %.1f MB", name, vc, a.getLong("size") / 1048576.0));
            String notes = a.optString("notes", "");
            if (!notes.isEmpty()) log.say(notes);
            app = a;
        } catch (Throwable t) {
            log.say("ERROR: the app update entry cannot be read: " + t);
        }
    }

    /** The list's "rom" record, when it is a later release than the installed one. The app only shows it. */
    private void pickRom(JSONObject r) {
        if (r == null || !offered(r) || !forThisPhone(r)) return;
        String v = r.optString("version");
        int now = Util.romDate(romVersion), listed = Util.romDate(v);
        if (now == 0 || listed == 0 || !r.optString("url").startsWith("https://")) { log.say("The ROM entry (" + v + ") cannot be compared with " + romVersion + "."); return; }
        if (listed <= now) { log.say("The ROM is up to date (" + romVersion + ")."); return; }
        log.say("New ROM version: " + v);
        rom = r;
    }

    /** The recoveries that were started on this model. */
    private void pickRecoveries(JSONArray a) {
        for (int i = 0; a != null && i < a.length(); i++) {
            JSONObject r = a.optJSONObject(i);
            if (r == null || !offered(r) || !forThisPhone(r)) continue;
            if (malformed(r, MAX_RECOVERY_SIZE) || r.optString("release").isEmpty()) { log.say("The list entry for the recovery " + r.optString("release") + " is malformed; ignoring it."); continue; }
            recoveries.add(r);
        }
    }

    static int parseInt(String s) {
        try { return Integer.parseInt(s.trim()); } catch (Throwable t) { return 0; }
    }
}
