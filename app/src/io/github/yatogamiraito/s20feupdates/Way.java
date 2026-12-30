/*
 * What this phone installs next by the list of releases (releases.json): the Plan for it, in packages, and in words.
 * Pure Java, so that it can be tested on a PC.
 *
 * Copyright (C) 2026 YatogamiRaito. GPL-2.0-or-later.
 */
package io.github.yatogamiraito.s20feupdates;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class Way {
    /** The app's own update, which comes before the rest; null when there is none. */
    Package app;
    /** What each restart installs, in order; not before the app's own update, which it may be needed for. */
    final List<Package> restarts = new ArrayList<>();
    /** The ROM the phone has, by its version in the list; null when the list does not know it. */
    String installed;
    /** The releases of the ROM it goes through; the last is the newest. */
    final List<String> through = new ArrayList<>();
    /** The recovery that is put in before the ROM, a newer one of ours; null when the phone's own does. */
    String recovery;
    /** Why the installed kernel is replaced by an older one; null when it is not. */
    String withdrawn;
    /** The newest ROM there is where the phone cannot be brought to it in parts; null when it can, or has it. */
    String whole;
    /** The newest ROM there is where the recovery the phone has installs none; null when it does, or has it. */
    String blocked;
    /** Why, in words for the log. */
    String problem;

    private Way() {}

    static Way of(Map<String, Object> list, Plan.Phone phone, String language) {
        Way w = new Way();
        Plan plan = Plan.of(list, phone);
        Map<String, Object> here = find(list, "rom", "id", phone.rom);
        if (here != null) w.installed = (String) here.get("version");
        for (List<Plan.Step> round : plan.rounds) {
            Plan.Step first = round.get(0), last = round.get(round.size() - 1);
            StringBuilder notes = new StringBuilder();
            for (Plan.Step s : round) {
                String n = notes(find(list, s.what, "version", s.version), language);
                if (n.isEmpty()) continue;
                if (notes.length() > 0) notes.append("\n\n");
                notes.append(s.version).append('\n').append(n);
            }
            Package p = new Package(first.what, last.version, (String) find(list, first.what, "version", last.version).get("id"), notes.toString());
            for (Plan.Step s : round) {
                p.files.add(s.file);
                if (s.what.equals("rom")) w.through.add(s.version);
            }
            if (first.what.equals("app")) { w.app = p; continue; }
            if (first.what.equals("recovery")) w.recovery = last.version;
            p.wrapped = first.what.equals("rom") && (phone.recovery == null || find(list, "recovery", "id", phone.recovery) == null);
            if (first.back) w.withdrawn = first.why;
            w.restarts.add(p);
        }
        // The recovery is only replaced for what it installs then.
        while (!w.restarts.isEmpty() && w.restarts.get(w.restarts.size() - 1).what.equals("recovery")) {
            w.restarts.remove(w.restarts.size() - 1);
            w.recovery = null;
        }
        // A new app may open what it says is missing, and is offered first.
        if (plan.problem != null && w.app == null) {
            w.problem = plan.problem + ": " + plan.detail;
            for (Object o : (List<?>) list.get("rom")) {
                Map<?, ?> r = (Map<?, ?>) o;
                boolean ours = "stable".equals(r.get("channel")) || "test".equals(phone.channel);
                boolean newer = w.installed == null || Plan.compare(w.installed, (String) r.get("version")) < 0;
                if (ours && newer && !r.containsKey("withdrawn") && ((List<?>) r.get("models")).contains(phone.model)) w.whole = (String) r.get("version");
            }
            if (phone.stock) { w.blocked = w.whole; w.whole = null; }
        }
        return w;
    }

    boolean hasRom() { return !through.isEmpty(); }

    /** The release notes of `r` in `language`, or else in English. */
    static String notes(Map<String, Object> r, String language) {
        Map<?, ?> all = (Map<?, ?>) r.get("notes");
        Object n = all == null ? null : all.containsKey(language) ? all.get(language) : all.get("en");
        return n == null ? "" : ((String) n).trim();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> find(Map<String, Object> list, String kind, String field, String value) {
        for (Object o : (List<Object>) list.get(kind)) {
            Map<String, Object> r = (Map<String, Object>) o;
            if (r.get(field).equals(value)) return r;
        }
        return null;
    }

    /**
     * The recovery the phone has, as the list calls it: what was put in from here last, `noted`, or what the recovery
     * said of itself as it last started, `said`. Both are taken away before a ROM update is asked for, so that one that
     * is not ours any more, and says nothing, is not taken for ours twice.
     */
    static String recovery(String noted, String said) {
        String s = noted != null && !noted.trim().isEmpty() ? noted : said;
        return s == null || s.trim().isEmpty() ? null : s.trim();
    }
}
