package io.github.yatogamiraito.s20feupdates;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * What the phone installs next, by the signed list of releases (releases.json). tools/plan.py tells the rules and holds
 * a list against them for every phone before it is published; tests/plan-cases.json is what both have to answer. Pure
 * Java, so that it can be tested on a PC.
 */
final class Plan {
    /** What a phone runs, each part as it calls itself; recovery is null where it is not ours, or not known. */
    static final class Phone {
        String model, channel, rom, kernel, app, recovery;
        /** The recovery is known to be Samsung's, which runs no zip of ours. */
        boolean stock;
        /** The bytes the cache partition has for packages. */
        long room;
    }

    static final class Step {
        String what, version, from;
        Map<String, Object> file;
        /** To an older version: only a kernel does that, when the installed one was withdrawn. */
        boolean back;
        /** Why that one was withdrawn. */
        String why;

        long size() { return (Long) file.get("size"); }

        @Override public String toString() {
            return what + " " + (from == null ? "" : from + " -> ") + version + (back ? " back" : "") + " " + file.get("sha256") + " " + size();
        }
    }

    /** Each round is installed by one restart, the app's by none. */
    final List<List<Step>> rounds = new ArrayList<>();
    /** Why the ROM stays as it is, in a word (recovery, unknown-rom, gap, needs, room), and what the word is about. */
    String problem, detail;

    private Plan() {}

    /** -1, 0 or 1: versions are three numbers, and 1.10.0 comes after 1.9.0. */
    static int compare(String a, String b) {
        String[] x = parts(a), y = parts(b);
        for (int i = 0; i < 3; i++) {
            int c = Integer.compare(Integer.parseInt(x[i]), Integer.parseInt(y[i]));
            if (c != 0) return c;
        }
        return 0;
    }

    private static String[] parts(String v) {
        if (!v.matches("(0|[1-9][0-9]{0,3})(\\.(0|[1-9][0-9]{0,3})){2}")) throw new IllegalArgumentException(v + " is no version");
        return v.split("\\.");
    }

    private static boolean older(Map<String, Object> a, Map<String, Object> b) { return compare(version(a), version(b)) < 0; }

    private static String version(Map<String, Object> r) { return (String) r.get("version"); }

    @SuppressWarnings("unchecked")
    private static <T> T get(Map<String, Object> m, String field) {
        Object v = m.get(field);
        if (v == null) throw new IllegalArgumentException("a release has no " + field);
        return (T) v;
    }

    private static List<Map<String, Object>> offered(List<Map<String, Object>> all, Phone p) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : all) {
            boolean ours = "stable".equals(r.get("channel")) || "test".equals(r.get("channel")) && "test".equals(p.channel);
            if (ours && !r.containsKey("withdrawn") && Plan.<List<Object>>get(r, "models").contains(p.model)) out.add(r);
        }
        return out;
    }

    private static Map<String, Object> find(List<Map<String, Object>> all, String field, String value) {
        for (Map<String, Object> r : all) if (r.get(field).equals(value)) return r;
        return null;
    }

    private static <T> T last(List<T> l) { return l.isEmpty() ? null : l.get(l.size() - 1); }

    private static Step step(String what, Map<String, Object> r, Map<String, Object> file, String from) {
        Step s = new Step();
        s.what = what;
        s.version = version(r);
        s.file = file;
        s.from = from;
        return s;
    }

    private void round(Step s) {
        List<Step> l = new ArrayList<>();
        l.add(s);
        rounds.add(l);
    }

    private void problem(String word, String about) {
        problem = word;
        detail = about;
    }

    static Plan of(Map<String, Object> list, Phone p) {
        Plan out = new Plan();
        List<Map<String, Object>> roms = get(list, "rom"), kernels = get(list, "kernel"), apps = get(list, "app"), recoveries = get(list, "recovery");
        Map<String, Object> here = find(roms, "id", p.rom);

        // The app comes first: it is what reads the list and does the rest.
        Map<String, Object> app = find(apps, "id", p.app), newest = null;
        for (Map<String, Object> r : offered(apps, p)) {
            String rom = (String) Plan.<Map<String, Object>>get(r, "needs").get("rom");
            if (rom == null || here != null && compare(version(here), rom) >= 0) newest = r;
        }
        if (app != null && newest != null && older(app, newest)) {
            app = newest;
            out.round(step("app", app, get(app, "file"), null));
        }

        if (p.stock) {
            out.problem("recovery", "the stock recovery installs nothing of ours");
            return out;
        }

        List<Map<String, Object>> can = offered(roms, p);
        if (here == null) {
            // Not a release of ours, or changed: no package fits it, and only the whole ROM does.
            out.problem("unknown-rom", can.isEmpty() ? null : version(last(can)));
            return out;
        }

        // The way through every release after the installed one, none passed over.
        List<Map<String, Object>> way = new ArrayList<>();
        way.add(here);
        for (Map<String, Object> r : can) {
            if (!older(here, r)) continue;
            if (!Plan.<Map<String, Object>>get(r, "from").containsKey(version(last(way)))) {
                out.problem("gap", version(last(way)) + " -> " + version(r));
                way.subList(1, way.size()).clear();
                break;
            }
            way.add(r);
        }

        // The recovery installs what follows, so ours is brought up first. Any other is left alone: see Package.wrapped.
        Map<String, Object> recovery = p.recovery == null ? null : find(recoveries, "id", p.recovery), want = last(offered(recoveries, p));
        if (want != null && recovery != null && older(recovery, want)) {
            recovery = want;
            out.round(step("recovery", want, get(want, "file"), null));
        }

        for (int i = 1; i < way.size(); i++) {
            Map<String, Object> r = way.get(i), needs = get(r, "needs");
            for (String kind : new String[] {"recovery", "app"}) {
                Map<String, Object> have = kind.equals("app") ? app : recovery;
                String need = (String) needs.get(kind);
                if (kind.equals("recovery") && have == null) continue;
                if (need != null && (have == null || compare(version(have), need) < 0))
                    out.problem("needs", version(r) + " needs " + kind + " " + need);
            }
            long big = delta(way, i).size();
            if (out.problem == null && big > p.room) out.problem("room", version(r) + " takes " + big + " bytes");
        }
        if (out.problem != null) way.subList(1, way.size()).clear();

        // As many packages to a restart as the cache partition holds.
        long room = 0;
        Map<String, Object> kernel = find(kernels, "id", p.kernel);
        for (int i = 1; i < way.size(); i++) {
            Step s = delta(way, i);
            if (s.size() > room) {
                out.rounds.add(new ArrayList<Step>());
                room = p.room;
            }
            last(out.rounds).add(s);
            room -= s.size();
            // A package writes the kernel only where the two ROMs have different ones.
            String own = get(way.get(i), "kernel");
            if (!own.equals(way.get(i - 1).get("kernel"))) kernel = find(kernels, "version", own);
        }

        // The newest kernel for the ROM the phone then has.
        Map<String, Object> fit = null;
        for (Map<String, Object> r : offered(kernels, p)) if (Plan.<List<Object>>get(r, "roms").contains(version(last(way)))) fit = r;
        if (fit != null && fit != kernel && (kernel == null || older(kernel, fit) || kernel.containsKey("withdrawn"))) {
            Step s = step("kernel", fit, get(fit, "file"), null);
            s.back = kernel != null && older(fit, kernel);
            if (s.back) s.why = get(kernel, "withdrawn");
            if (s.size() <= p.room) out.round(s);
            else if (out.problem == null) out.problem("room", "kernel " + s.version + " takes " + s.size() + " bytes");
        }
        return out;
    }

    private static Step delta(List<Map<String, Object>> way, int i) {
        String from = version(way.get(i - 1));
        return step("rom", way.get(i), get(get(way.get(i), "from"), from), from);
    }
}
