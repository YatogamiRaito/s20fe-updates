package io.github.yatogamiraito.s20feupdates;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

/** Runs on a PC: java PlanTest plan-cases.json. Holds Plan and Json against what tools/plan.py answered. */
public final class PlanTest {
    static int failed;

    static void check(String what, boolean ok) {
        if (!ok) failed++;
        if (!ok || what.length() > 0 && !what.startsWith(" ")) System.out.println((ok ? "PASS  " : "FAIL  ") + what);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Object o) { return (Map<String, Object>) o; }

    static boolean refused(String text) {
        try { Json.read(text); return false; } catch (Json.Malformed e) { return true; }
    }

    static String told(Plan p) {
        StringBuilder b = new StringBuilder();
        for (List<Plan.Step> r : p.rounds) b.append(r).append('\n');
        return b + p.problem + "\n" + p.detail;
    }

    @SuppressWarnings("unchecked")
    static String told(Map<String, Object> p) {
        StringBuilder b = new StringBuilder();
        for (Object r : (List<Object>) p.get("rounds")) {
            String sep = "[";
            for (Object o : (List<Object>) r) {
                Map<String, Object> s = map(o);
                b.append(sep).append(s.get("what")).append(' ').append(s.containsKey("from") ? s.get("from") + " -> " : "").append(s.get("version"))
                        .append(s.containsKey("back") ? " back" : "").append(' ').append(s.get("sha256")).append(' ').append(s.get("size"));
                sep = ", ";
            }
            b.append("]\n");
        }
        return b + "" + p.get("problem") + "\n" + p.get("detail");
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        Object all = Json.read(new String(Files.readAllBytes(Paths.get(args[0])), StandardCharsets.UTF_8));
        int n = 0, steps = 0;
        for (Object c : (List<Object>) all) {
            for (Object o : (List<Object>) map(c).get("phones")) {
                Map<String, Object> f = map(map(o).get("phone"));
                Plan.Phone p = new Plan.Phone();
                p.model = (String) f.get("model");
                p.channel = (String) f.get("channel");
                p.rom = (String) f.get("rom");
                p.kernel = (String) f.get("kernel");
                p.app = (String) f.get("app");
                p.recovery = (String) f.get("recovery");
                p.room = (Long) f.get("room");
                p.stock = Boolean.TRUE.equals(f.get("stock"));
                Plan got = Plan.of(map(map(c).get("list")), p);
                String want = told(map(map(o).get("plan")));
                check(" case " + n + ": " + told(got) + "\nand tools/plan.py says\n" + want, told(got).equals(want));
                n++;
                steps += got.rounds.size();
            }
        }
        check(n + " phones plan as tools/plan.py does, " + steps + " rounds", failed == 0 && n > 500 && steps > 300);
        check("1.10.0 comes after 1.9.0", Plan.compare("1.10.0", "1.9.0") == 1 && Plan.compare("1.9.0", "1.9.0") == 0);
        check("a string with escapes", "a\"\\\n\u00fc".equals(Json.read("\"a\\\"\\\\\\n\\u00fc\"")));
        boolean ok = true;
        for (String t : new String[] {"", "{", "{\"a\":1,\"a\":2}", "[1,]", "{\"a\":1,}", "1.5", "1e3", "01", "-0", "1 2", "\"a", "\"\\x\"", "nul",
                "[1 2]", "{a:1}", "\"\n\"", "99999999999999999999", "-", new String(new char[99]).replace("\0", "[")}) {
            if (!refused(t)) { ok = false; System.out.println("read: " + t); }
        }
        check("malformed text is refused", ok);
        System.exit(failed == 0 ? 0 : 1);
    }
}
