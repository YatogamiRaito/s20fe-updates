/*
 * The starts of the phone, from the report the ROM's boot-time script writes (see Health). One line per start, oldest
 * first: "<boot id> <reset reason> <date>". The script writes the line early in the start with "-" for the date and
 * puts the date in when Android has started.
 *
 * So "-" only says that the date is missing. That start did not finish when the phone crashed out of it, which the
 * reset reason of the start after it tells. After an ordinary restart or power-off nothing tells whether it had
 * finished, and when the start that is running now has no date either, the script does not get to write dates on this
 * phone and no missing date means anything. Pure Java, tested on a PC (tests/).
 *
 * Copyright (C) 2026 YatogamiRaito. GPL-2.0-or-later.
 */
package io.github.yatogamiraito.s20feupdates;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

final class Starts {
    /** Samsung reset reasons (/proc/reset_reason) that mean the phone did not restart on purpose: kernel panic,
     *  watchdog, sudden power loss, warm reset, heat. */
    static final Pattern UNEXPECTED = Pattern.compile("^(KP|DP|SP|WP|TP)ON$");

    /** The reset reasons of the starts that have a date in the period asked for. */
    final List<String> reasons = new ArrayList<>();
    /** Starts without a date that a crash ended, and those where it is not known whether they finished. */
    int unfinished, unknown;

    /** bootId: the start that is running now; since: ms, starts before it are left out. */
    static Starts read(String report, String bootId, long since) {
        Starts r = new Starts();
        String now = bootId.contains("-") ? bootId.substring(0, bootId.indexOf('-')) : bootId;
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        List<String[]> starts = new ArrayList<>();      // boot id, reason
        List<Long> dates = new ArrayList<>();           // null: none
        boolean in = false, dated = false;
        for (String l : report.split("\n")) {
            if (l.startsWith("boots")) { in = true; continue; }
            if (in && !l.startsWith("  ")) in = false;
            if (!in) continue;
            String[] p = l.trim().split(" ", 3);
            if (p.length < 3) continue;
            Long d = null;
            if (!p[2].equals("-")) try { d = f.parse(p[2]).getTime(); } catch (ParseException e) { continue; }
            starts.add(p);
            dates.add(d);
            if (d != null && p[0].equals(now)) dated = true;
        }
        for (int i = 0; i < starts.size(); i++) {
            Long d = dates.get(i);
            if (d != null) { if (d >= since) r.reasons.add(starts.get(i)[1]); continue; }
            if (starts.get(i)[0].equals(now)) continue;     // the app is running: this one finished
            // it was before the next start that has a date: old when that one is
            int next = i + 1;
            while (next < dates.size() && dates.get(next) == null) next++;
            if (next < dates.size() && dates.get(next) < since) continue;
            if (dated && i + 1 < starts.size() && UNEXPECTED.matcher(starts.get(i + 1)[1]).matches()) r.unfinished++;
            else r.unknown++;
        }
        return r;
    }
}
