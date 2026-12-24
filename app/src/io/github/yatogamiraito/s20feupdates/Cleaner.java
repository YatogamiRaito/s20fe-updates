/*
 * Removes what identifies a person or a phone from the text of a problem report, line by line, before anything is
 * stored: serial numbers, IMEI and SIM numbers, e-mail addresses, phone numbers, the unique half of MAC addresses,
 * Wi-Fi names, the phone's own name, coordinates, public IPv6 addresses and, in SELinux denials, the names of the
 * user's and the apps' files. A phone number is recognised by a country code, a leading 0 or the field it stands in;
 * bare digits without any of these stay, as they could be anything.
 *
 * Logs are full of numbers that only look personal (pointers, nanosecond clocks, "camera.provider@2.4.so"), and
 * those are what a report is for; every rule is as narrow as it can be. Pure Java, tested on a PC (tests/).
 *
 * Copyright (C) 2026 YatogamiRaito. GPL-2.0-or-later.
 */
package io.github.yatogamiraito.s20feupdates;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class Cleaner {
    static final Pattern EMAIL = Pattern.compile("(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]+@((?:[A-Za-z0-9-]+\\.)+[A-Za-z]{2,24})(?![A-Za-z0-9-])");
    // An address may follow a label ("SA:", "DA:") and be followed by ":name"; a longer row of hex pairs (a certificate
    // fingerprint, an NFC command) is something else.
    static final Pattern MAC = Pattern.compile("(?<![0-9A-Fa-f])(?<!(?<![0-9A-Za-z])(?!(?<!:)(?:DA|da):)[0-9A-Fa-f]{2}:)((?:[0-9A-Fa-f]{2}:){3})(?:[0-9A-Fa-f]{2}:){2}[0-9A-Fa-f]{2}(?![0-9A-Fa-f])(?!:[0-9A-Fa-f]{2}(?![0-9A-Za-z_]))");
    /** "address:<name>", as the Wi-Fi service writes a network (after macs()). */
    static final Pattern AP_NAME = Pattern.compile("(:xx:xx:xx:)<(?!wifi-name>).+>");
    static final Pattern DIGITS = Pattern.compile("(?<![A-Za-z0-9])(?<!\\d[._])\\d{15,20}(?!\\w|\\.\\d)");
    static final Pattern PHONE = Pattern.compile("(?<![\\w+/])(?:\\+|%2B)\\d{10,14}(?!\\w)");
    /** With gaps: "+90 532 123 45 67", "0532 123 45 67", "(555) 123-4567". */
    static final Pattern PHONE_GAPS = Pattern.compile("(?<![\\w+/.:-])(?:\\+\\d{1,3}(?:[ -]\\(?\\d{2,4}\\)?){3,5}|0\\d{3} \\d{3} \\d{2} ?\\d{2}|\\(\\d{3}\\) ?\\d{3}-\\d{4})(?![\\w.:-])");
    /** In one piece with the leading 0 of a national number. */
    static final Pattern PHONE_HOME = Pattern.compile("(?<![\\w+/.:#-])(?<!\\w\\[)0[1-9]\\d{8,9}(?![\\w.:-]|/)");
    static final Pattern PHONE_URI = Pattern.compile("\\b((?:tel|sms|smsto|mmsto):)(?:%2B|[+(])?\\d[\\d ()*-]{3,}[\\d*]");
    static final Pattern PHONE_FIELD = Pattern.compile("(\\\\?\"(?:phone_?|mobile_?)?number\\\\?\" ?: ?\\\\?\")[+\\d][\\d ()-]{5,}(?=\\\\?\")", Pattern.CASE_INSENSITIVE);
    static final Pattern SSID = Pattern.compile("((?<![A-Za-z])(?:m|wifi_)?(?:SSID|Ssid|ssid) ?[:=] ?)(?!\"?<|null|\"\"|0x)(\"[^\"]*\"|[^\\s,\"\\]}]+)");
    static final Pattern PLACE = Pattern.compile("(?i)(location\\[\\w+ |\\blat(?:itude)?\"? ?[=:] ?|\\b(?:lon|lng|long)(?:itude)?\"? ?[=:] ?)-?\\d{1,3}\\.\\d{3,}(,-?\\d{1,3}\\.\\d{3,})?");
    static final Pattern IP6 = Pattern.compile("(?<![0-9A-Za-z:.])([23][0-9A-Fa-f]{3}:[0-9A-Fa-f]{1,4}):[0-9A-Fa-f:]*[0-9A-Fa-f](?![0-9A-Za-z:])");
    static final Pattern CALLER = Pattern.compile("((?:mCallIncomingNumber|mLine1Number|mVoiceMailNumber|incomingNumber|msisdn|subscriberId|iccId|imsi) ?[=:] ?)(?!null|\\{|\\[)[^\\s,}\\]]+", Pattern.CASE_INSENSITIVE);

    /** The kernel writes a value with a space, a quote or a non-ASCII letter in it as bare hex. */
    static final Pattern AUDIT_HEX = Pattern.compile("(?<![\\w-])(name|path|cwd|exe|comm|ocomm|proctitle)=([0-9A-F]{2,})(?=\\s|$)");
    static final Pattern AUDIT_FILE = Pattern.compile("(?<![\\w-])(name|path|cwd|exe|proctitle)=\"([^\"]*)(?:\"|$)");
    static final Pattern AUDIT_TYPE = Pattern.compile("(?<!\\w)(?:tcontext|obj)=\\w+:\\w+:(\\w+)");
    /** What the user's storage and the private files of apps are labelled. */
    static final Pattern USER_TYPE = Pattern.compile("\\w*app_(?:exec_)?data_file\\w*|sdk_sandbox_data_file|shell_data_file|media_\\w*|mnt_\\w*|fuse\\w*|\\w*sdcard\\w*|\\w*fat|ntfs\\w*");
    static final Pattern USER_PATH = Pattern.compile("((?:/storage/(?:emulated/\\d+|self/primary|[^/]+)|/sdcard|/mnt/(?!vendor/|product/)[^/]+/(?:\\d+/)?[^/]+(?:/\\d+)?"
            + "|/data/media/\\d+|/data/(?:data|user(?:_de)?/\\d+)/[^/]+)/).+");

    private final List<String[]> exact = new ArrayList<>();     // value, replacement
    private final List<String> wifi = new ArrayList<>();        // known Wi-Fi names
    private final List<String> operators = new ArrayList<>();   // SIM operator codes: an IMSI starts with one

    /** Takes the lines of "collect.sh secrets": kind, tab, value. */
    void learn(Collection<String> lines) {
        for (String l : lines) {
            int t = l.indexOf('\t');
            if (t < 0) continue;
            String kind = l.substring(0, t), v = l.substring(t + 1).trim();
            if (kind.equals("operator")) { if (v.matches("\\d{5,6}")) operators.add(v); }
            else if (kind.equals("ssid")) { if (v.length() > 0 && !wifi.contains(v)) wifi.add(v); }
            else if (kind.equals("name")) { if (v.length() >= 4) add(v, "<phone-name>"); }
            else if (kind.equals("serial")) { if (v.length() >= 6 && !v.matches("0+|unknown")) add(v, "<serial>"); }
        }
        // longest first, so that a value inside another one cannot leave a rest behind
        exact.sort((a, b) -> b[0].length() - a[0].length());
        wifi.sort((a, b) -> b.length() - a.length());
    }

    private void add(String v, String r) {
        for (String[] e : exact) if (e[0].equals(v)) return;
        exact.add(new String[] {v, r});
    }

    String clean(String s) {
        if (s.contains("avc:") || s.contains("audit(")) s = audit(s);      // first: it makes hidden text readable for the rest
        for (String[] e : exact) if (s.contains(e[0])) s = s.replace(e[0], e[1]);
        // a Wi-Fi name can be an ordinary word: in quotes it is replaced everywhere, bare only in lines about Wi-Fi
        if (s.indexOf('"') >= 0) for (String w : wifi) if (s.contains(w)) s = s.replace("\"" + w + "\"", "\"<wifi-name>\"").replace("\"" + w + "\\\"", "\"<wifi-name>\\\"");
        if (any(s, "wlan", "wifi", "Wifi", "WiFi", "WIFI", "wpa_", "supplicant", "Passpoint", "ANQP"))
            for (String w : wifi) if (w.length() >= 4 && s.contains(w)) s = s.replace(w, "<wifi-name>");
        // one pass over the line decides which of the (slower) patterns can match at all
        int colons = 0, run = 0, longest = 0;
        boolean at = false, plus = false;
        for (int i = 0, n = s.length(); i < n; i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') { if (++run > longest) longest = run; continue; }
            run = 0;
            if (c == ':') colons++; else if (c == '@') at = true; else if (c == '+') plus = true;
        }
        if (at) s = emails(s);
        if (colons >= 5) { s = macs(s); if (s.contains(":xx:xx:xx:<")) s = AP_NAME.matcher(s).replaceAll("$1<wifi-name>"); }
        if (colons >= 2) s = IP6.matcher(s).replaceAll("$1:<ip6>");
        if (longest >= 15) s = numbers(s);
        if ((plus || s.contains("%2B")) && longest >= 10) s = PHONE.matcher(s).replaceAll("<phone-number>");
        if (longest >= 10) s = PHONE_HOME.matcher(s).replaceAll("<phone-number>");
        if (longest >= 3 && (plus || s.indexOf('(') >= 0 || s.contains(" 0") || s.startsWith("0"))) s = gaps(s);
        if (any(s, "tel:", "sms:", "smsto:", "mmsto:")) s = PHONE_URI.matcher(s).replaceAll("$1<phone-number>");
        if (longest >= 5 && any(s, "umber\"", "umber\\\"", "UMBER\"")) s = PHONE_FIELD.matcher(s).replaceAll("$1<phone-number>");
        if (any(s, "SSID", "Ssid", "ssid")) s = SSID.matcher(s).replaceAll("$1<wifi-name>");
        if (longest >= 3 && any(s, "ocation[", "atitude", "ongitude", "lat=", "lat:", "lon=", "lon:", "lng=", "lng:", "long=", "LAT=", "LON=")) s = PLACE.matcher(s).replaceAll("$1<place>");
        if (longest >= 5 && any(s, "Number", "number", "sisdn", "SISDN", "ubscriberId", "ccId", "ccid", "msi", "MSI")) s = CALLER.matcher(s).replaceAll("$1<number>");
        return s;
    }

    private static boolean any(String s, String... words) {
        for (String w : words) if (s.contains(w)) return true;
        return false;
    }

    /**
     * SELinux denials and the other audit records: decodes the hex values and takes out the names of files that are the
     * user's or an app's own. The storage or the app they are in stays, and so does everything about system files.
     */
    static String audit(String s) {
        StringBuilder all = new StringBuilder();
        // a record the kernel had to cut loses its line end: the next one follows on the same line
        for (String r : s.split("(?=audit\\()")) {
            Matcher m = AUDIT_HEX.matcher(r);
            StringBuilder b = new StringBuilder();
            int from = 0;
            // servicemanager's own denials name a service, never in hex
            if (!r.contains("service_manager")) for (; m.find(); from = m.end()) b.append(r, from, m.start()).append(m.group(1)).append("=\"").append(unhex(m.group(2))).append('"');
            r = b.append(r, from, r.length()).toString();
            Matcher t = AUDIT_TYPE.matcher(r);
            boolean user = !t.find() || USER_TYPE.matcher(t.group(1)).matches();     // cut before the label: could be anything
            m = AUDIT_FILE.matcher(r);
            b = new StringBuilder();
            for (from = 0; m.find(); from = m.end()) {
                String k = m.group(1), v = m.group(2), c = USER_PATH.matcher(v).replaceFirst("$1<file-name>");
                if (user && c.equals(v) && !v.equals("/") && (k.equals("name") || k.equals("path"))) c = "<file-name>";
                b.append(r, from, m.start()).append(k).append("=\"").append(c).append('"');
            }
            all.append(b).append(r, from, r.length());
        }
        return all.toString();
    }

    private static String unhex(String h) {
        byte[] d = new byte[h.length() / 2];
        for (int i = 0; i < d.length; i++) {
            int c = Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
            d[i] = (byte) (c < 0x20 || c == 0x7f ? ' ' : c == '"' ? '\'' : c);
        }
        return new String(d, StandardCharsets.UTF_8);
    }

    static String emails(String s) {
        Matcher m = EMAIL.matcher(s);
        StringBuilder b = null;
        int from = 0;
        while (m.find()) {
            String d = m.group(1).toLowerCase();
            // "camera.provider@2.4.so", "1234@com.android.vending": versions, files and packages, not addresses
            if (d.matches("[0-9.]+[a-z]+") || d.matches(".*\\.(so|jar|apk|apex|dex|odex|vdex|oat|art|rc|xml)")
                    || d.matches("(com|org|net|io|android|vendor|androidx)\\..*")) continue;
            if (b == null) b = new StringBuilder();
            b.append(s, from, m.start()).append("<email>");
            from = m.end();
        }
        return b == null ? s : b.append(s, from, s.length()).toString();
    }

    static String macs(String s) {
        Matcher m = MAC.matcher(s);
        StringBuilder b = null;
        int from = 0;
        while (m.find()) {
            String v = m.group().toLowerCase();
            if (v.equals("00:00:00:00:00:00") || v.equals("02:00:00:00:00:00") || v.equals("ff:ff:ff:ff:ff:ff")) continue;
            if (b == null) b = new StringBuilder();
            b.append(s, from, m.start()).append(m.group(1)).append("xx:xx:xx");    // the maker's half stays
            from = m.end();
        }
        return b == null ? s : b.append(s, from, s.length()).toString();
    }

    /** A number written with gaps has 10 to 14 digits; "+1 200 300 40" or a row of small numbers is not one. */
    static String gaps(String s) {
        Matcher m = PHONE_GAPS.matcher(s);
        StringBuilder b = null;
        int from = 0;
        while (m.find()) {
            int n = 0;
            for (int i = m.start(); i < m.end(); i++) if (Character.isDigit(s.charAt(i))) n++;
            if (n < 10 || n > 14) continue;
            if (b == null) b = new StringBuilder();
            b.append(s, from, m.start()).append("<phone-number>");
            from = m.end();
        }
        return b == null ? s : b.append(s, from, s.length()).toString();
    }

    String numbers(String s) {
        Matcher m = DIGITS.matcher(s);
        StringBuilder b = null;
        int from = 0;
        while (m.find()) {
            String v = m.group(), r = null;
            if (v.length() == 15) {
                for (String o : operators) if (v.startsWith(o)) { r = "<imsi>"; break; }
                if (r == null && luhn(v)) r = "<imei>";
            } else if (v.length() == 16) {
                // IMEI + software version: the first 14 digits start with a type code of 01, 35, 86 or 99
                if (v.matches("(01|35|86|99)\\d{14}")) r = "<imei>";
            } else if (v.length() >= 18 && v.startsWith("89")) r = "<sim-number>";
            if (r == null) continue;
            if (b == null) b = new StringBuilder();
            b.append(s, from, m.start()).append(r);
            from = m.end();
        }
        return b == null ? s : b.append(s, from, s.length()).toString();
    }

    static boolean luhn(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            int d = s.charAt(s.length() - 1 - i) - '0';
            if ((i & 1) == 1) { d *= 2; if (d > 9) d -= 9; }
            n += d;
        }
        return n % 10 == 0;
    }

    // ---------------------------------------------------------------- warnings

    /** The level letter of a "logcat -v threadtime" line (date time pid tid LEVEL tag: text), or 0. */
    static char level(String l) {
        int i = 0, n = l.length();
        for (int f = 0; f < 4; f++) {                      // skip date, time, pid, tid
            int st = i;
            while (i < n && l.charAt(i) != ' ') i++;
            if (i == st || i >= n) return 0;
            if (f == 0 && (i - st != 5 || l.charAt(st + 2) != '-')) return 0;
            while (i < n && l.charAt(i) == ' ') i++;
        }
        if (i + 1 >= n || l.charAt(i + 1) != ' ') return 0;
        char c = l.charAt(i);
        return "VDIWEFS".indexOf(c) >= 0 ? c : 0;
    }

    /** The first line of a dropbox record with the end of an earlier start's kernel log. */
    static boolean lastKernelLog(String l) { return l.contains(" SYSTEM_LAST_KMSG") && l.matches("\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d SYSTEM_LAST_KMSG.*"); }

    static boolean logWarning(String l) { char c = level(l); return c == 'W' || c == 'E' || c == 'F'; }

    /** The tag of a threadtime line that level() accepted. */
    static String tag(String l) {
        String[] p = l.split(" +", 6);
        if (p.length < 6) return "?";
        int c = p[5].indexOf(": ");
        if (c < 0) c = p[5].indexOf(':');
        return (c < 0 ? p[5] : p[5].substring(0, c)).trim();
    }

    /** True for a "dmesg -r" line of level warning or worse ("<4>[..." ; the low 3 bits are the level). */
    static boolean kernelWarning(String l) {
        int a = l.indexOf('<'), b = l.indexOf('>');
        if (a < 0 || a > 6 || b < a + 2 || b > a + 5) return false;
        try { return (Integer.parseInt(l.substring(a + 1, b)) & 7) <= 4; } catch (NumberFormatException e) { return false; }
    }
}
